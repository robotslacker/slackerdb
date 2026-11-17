package org.slackerdb.dbsyncer.engine;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.slackerdb.dbsyncer.config.ConfigFingerprint;
import org.slackerdb.dbsyncer.config.SyncConfig;
import org.slackerdb.dbsyncer.source.SourceConnections;
import org.slackerdb.dbsyncer.source.SnapshotConsumer;
import org.slackerdb.dbsyncer.source.SnapshotTableConsumer;
import org.slackerdb.dbsyncer.source.mysql.MySqlDdlApplier;
import org.slackerdb.dbsyncer.source.mysql.MySqlSource;
import org.slackerdb.dbsyncer.source.postgres.PostgresSource;
import org.slackerdb.dbsyncer.state.SyncStateStore;
import org.slackerdb.dbsyncer.target.DuckDbDdlGenerator;
import org.slackerdb.dbsyncer.target.DuckDbTarget;
import org.slackerdb.dbsyncer.target.DuckDbWriter;
import org.slackerdb.dbsyncer.target.TableMapping;
import org.slackerdb.dbsyncer.target.TableRouter;
import org.slf4j.Logger;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 *
 *
 */
public final class JobRuntime {

    private SyncConfig config;
    private SyncConfig.JobConfig job;
    private SyncConfig.TargetConfig targetConfig;
    private String configHash;
    private final DuckDbTarget target;
    private final SyncStateStore stateStore;
    private final DuckDbWriter writer;
    private final Logger logger;
    private final SyncMetrics metrics = new SyncMetrics();
    private final Object stateLock = new Object();

    private volatile JobState state = JobState.STOPPED;
    private volatile String lastError;
    private volatile String lastFailedDdl;
    private volatile boolean resyncRequested;
    private volatile Map<String, TableMapping> currentByKey;
    private volatile ScheduledExecutorService flusher;
    private final BatchBuffer buffer = new BatchBuffer();
    private volatile int flushFailures;
    private volatile boolean flushFailed;
    private volatile boolean stopRequested;
    private volatile boolean orphaned;
    private volatile TxPosition position;
    private volatile long startedAt;
    private volatile String runId;
    private volatile long completedAt;

    private Thread runner;
    private PostgresSource source;
    private MySqlSource mysqlSource;
    private List<TableMapping> mappings = new ArrayList<>();

    public JobRuntime(SyncConfig config, SyncConfig.JobConfig job, String configHash,
                      DuckDbTarget target, SyncStateStore stateStore, DuckDbWriter writer, Logger logger) {
        this.config = config;
        this.job = job;
        this.targetConfig = config.targets.get(job.target);
        this.configHash = configHash;
        this.target = target;
        this.stateStore = stateStore;
        this.writer = writer;
        this.logger = logger;
    }

    public String name() {
        return job.name;
    }

    public JobState state() {
        return state;
    }

    public String lastError() {
        return lastError;
    }

    public boolean orphaned() {
        return orphaned;
    }

    public SyncConfig.JobConfig job() {
        return job;
    }

    public void cleanupReplication() {
        PostgresSource.cleanupReplication(job, config.connections.get(job.source), logger);
    }

    public String configHash() {
        return configHash;
    }

    public void markOrphaned() {
        this.orphaned = true;
    }

    public void replaceDefinition(SyncConfig config, SyncConfig.JobConfig job, String configHash) {
        this.config = config;
        this.job = job;
        this.targetConfig = config.targets.get(job.target);
        this.configHash = configHash;
        this.orphaned = false;
    }

    // ------------------------------------------------------------------ start/stop

    public JobState start(boolean resync) {
        synchronized (stateLock) {
            if (state.isRunning()) {
                if (resync) {
                    throw new IllegalStateException("job is running; stop it before resync");
                }
                return state;
            }
            if (state == JobState.STOPPING) {
                return state;
            }
            if (orphaned) {
                return state;
            }
            stopRequested = false;
            lastError = null;
            resyncRequested = resync;
            flushFailures = 0;
            flushFailed = false;
            completedAt = 0;
            startedAt = System.currentTimeMillis();
            metrics.reset();
            runId = UUID.randomUUID().toString();
            setState(JobState.STARTING);
            try {
                stateStore.insertRun(runId, job.name, "RUNNING");
            } catch (SQLException e) {
                logger.warn("[DBSYNCER][{}] cannot insert run record: {}", job.name, e.getMessage());
            }
            persistJob();
            runner = new Thread(this::run, "dbsync-" + job.name);
            runner.setDaemon(true);
            runner.start();
            return state;
        }
    }

    public JobState stop(boolean wait, long timeoutMs) {
        synchronized (stateLock) {
            if (state == JobState.STOPPED && runner == null) {
                return state;
            }
            //
            //
            if (state.isTerminal() && state != JobState.STOPPING) {
                setState(JobState.STOPPED);
                markStopped();
                return state;
            }
            if (state != JobState.STOPPING) {
                setState(JobState.STOPPING);
            }
            stopRequested = true;
            PostgresSource current = source;
            if (current != null) {
                current.stop();
            }
            MySqlSource currentMysql = mysqlSource;
            if (currentMysql != null) {
                currentMysql.stop();
            }
            Thread thread = runner;
            if (thread != null) {
                thread.interrupt();
            }
            if (!wait) {
                return state;
            }
            long deadline = System.currentTimeMillis() + Math.max(1000, timeoutMs);
            while (state == JobState.STOPPING && System.currentTimeMillis() < deadline) {
                try {
                    stateLock.wait(Math.max(50, deadline - System.currentTimeMillis()));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return state;
        }
    }

    private void run() {
        lastFailedDdl = null;
        try {
            runJob();
        } catch (SyncPauseException e) {
            lastError = e.getMessage();
            transition(JobState.PAUSED);
            logger.warn("[DBSYNCER][{}] paused: {}", job.name, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            transition(flushFailed ? JobState.PAUSED : JobState.STOPPED);
        } catch (Exception e) {
            lastError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            transition(flushFailed ? JobState.PAUSED
                    : stopRequested ? JobState.STOPPED : JobState.FAILED);
            logger.error("[DBSYNCER][{}] job failed: {}", job.name, lastError, e);
        } finally {
            PostgresSource current = source;
            if (current != null) {
                current.stop();
            }
            MySqlSource currentMysql = mysqlSource;
            if (currentMysql != null) {
                currentMysql.stop();
            }
            stopFlusher();
            flushBufferQuietly();
            if (state != JobState.PAUSED && state != JobState.FAILED && state != JobState.COMPLETED) {
                transition(JobState.STOPPED);
            }
            if (orphaned) {
                cleanupReplication();
            }
            completedAt = System.currentTimeMillis();
            try {
                stateStore.finishRun(runId, state.name(), lastError,
                        metrics.eventsRead.get(), metrics.eventsApplied.get());
            } catch (SQLException e) {
                logger.warn("[DBSYNCER][{}] cannot finish run record: {}", job.name, e.getMessage());
            }
            markStopped();
        }
    }

    private void runJob() throws Exception {
        logger.info("[DBSYNCER][{}] starting (source={}, target={}, mode={})",
                job.name, job.source, job.target, job.mode.yaml);
        SyncConfig.ConnectionConfig connection = config.connections.get(job.source);
        if (connection == null) {
            throw new IllegalStateException("unknown source connection [" + job.source + "]");
        }
        SyncStateStore.Checkpoint startupCheckpoint = stateStore.loadCheckpoint(job.name);
        boolean requestedResync = resyncRequested || startupCheckpoint == null;
        resyncRequested = false;
        if (requestedResync) {
            // Clear before mapping resolution: a failed resync leaves no checkpoint,
            // so the next start retries resync automatically.
            stateStore.clearCheckpoint(job.name);
            stateStore.clearTableStates(job.name);
        }
        try (Connection sourceConnection = SourceConnections.open(connection)) {
            TableRouter router = new TableRouter(config, connection, targetConfig, job, target.catalog());
            mappings = router.resolve(sourceConnection);
        }
        Map<String, TableMapping> byKey = new ConcurrentHashMap<>();
        Set<TableMapping> forcedSnapshots = new LinkedHashSet<>();
        List<TableMapping> active = new ArrayList<>();

        Map<String, SyncStateStore.TableState> startupStates = stateStore.loadTableStates(job.name);
        boolean resync = requestedResync || needsSnapshot(startupStates);
        logger.info("[DBSYNCER][{}] resync decision: requested={}, checkpoint={}, states={}, resync={}",
                job.name, requestedResync, startupCheckpoint != null, startupStates.size(), resync);
        if (resync) {
            stateStore.clearCheckpoint(job.name);
            stateStore.clearTableStates(job.name);
            logger.info("[DBSYNCER][{}] resync: clearing checkpoint and rebuilding all target tables",
                    job.name);
            active.addAll(mappings);
            forcedSnapshots.addAll(mappings);
        } else {
            for (TableMapping mapping : mappings) {
                SchemaCheck check = target.call(() -> {
                    Connection targetConnection = target.connection();
                    if (!DuckDbDdlGenerator.tableExists(targetConnection,
                            mapping.target().catalog, mapping.target().schema, mapping.target().table)) {
                        return new SchemaCheck(true, List.of("table missing"));
                    }
                    return new SchemaCheck(false,
                            DuckDbDdlGenerator.schemaMismatch(targetConnection, mapping.target()));
                });
                if (check.missing()) {
                    forcedSnapshots.add(mapping);
                    active.add(mapping);
                    logger.info("[DBSYNCER][{}] target {} does not exist, full snapshot required",
                            job.name, mapping.target().qualifiedName());
                } else if (!check.differences().isEmpty()) {
                    logger.warn("[DBSYNCER][{}] target schema mismatch for {}: {}; table abandoned for this run",
                            job.name, mapping.target().qualifiedName(), String.join("; ", check.differences()));
                } else {
                    active.add(mapping);
                }
            }
        }
        if (active.isEmpty()) {
            throw new SyncPauseException("all tables abandoned due to target schema mismatch");
        }
        mappings = new CopyOnWriteArrayList<>(active);
        for (TableMapping mapping : mappings) {
            byKey.put(mapping.sourceKey(), mapping);
        }
        if (resync) {
            writer.rebuild(mappings);
        } else {
            writer.prepare(mappings);
        }
        if (connection.type == SyncConfig.SourceType.POSTGRES) {
            runPostgres(connection, byKey, forcedSnapshots, resync);
        } else {
            runMySql(connection, byKey, forcedSnapshots, resync);
        }
    }

    private record SchemaCheck(boolean missing, List<String> differences) {
    }

    private void runPostgres(SyncConfig.ConnectionConfig connection, Map<String, TableMapping> byKey,
                             Set<TableMapping> forcedSnapshots, boolean resync) throws Exception {
        SyncStateStore.Checkpoint checkpoint = stateStore.loadCheckpoint(job.name);
        source = new PostgresSource(connection, job, mappings, config.defaults.reconnect,
                this::flushBuffer, logger);
        PostgresSource.Prepared prepared = source.prepare(
                checkpoint == null ? 0 : checkpoint.toPosition().lsn);
        Map<String, SyncStateStore.TableState> tableStates = stateStore.loadTableStates(job.name);
        TxPosition checkpointPosition = checkpoint == null
                ? TxPosition.pg(prepared.startLsn())
                : checkpoint.toPosition();
        position = checkpointPosition;

        boolean forcedSnapshot = !forcedSnapshots.isEmpty();
        if (forcedSnapshot || (job.mode.includesSnapshot() && needsSnapshot(tableStates))) {
            transition(JobState.SNAPSHOT);
            if (resync) {
                long snapshotLsn = source.snapshotAll(job.snapshot, resyncConsumer(byKey));
                checkpointPosition = TxPosition.pg(snapshotLsn);
                position = checkpointPosition;
                saveCheckpoint(checkpointPosition);
            } else {
                if (checkpoint == null) {
                    saveCheckpoint(checkpointPosition);
                }
                snapshotAll(byKey, tableStates, forcedSnapshots, (mapping, consumer) ->
                        source.snapshotTable(mapping, job.snapshot, consumer));
            }
            if (job.mode == SyncConfig.JobMode.SNAPSHOT) {
                transition(JobState.COMPLETED);
                return;
            }
        }
        if (!job.mode.includesCdc()) {
            transition(JobState.COMPLETED);
            return;
        }

        transition(JobState.STREAMING);
        long startLsn = checkpointPosition.lsn;
        if (startLsn <= 0) {
            startLsn = prepared.startLsn();
        }
        currentByKey = byKey;
        startFlusher();
        source.startWal(startLsn, batch -> {
            if (stopRequested) {
                throw new InterruptedException("stopped");
            }
            buffer.add(batch);
            if (buffer.size() >= config.defaults.batch.maxBufferedEvents
                    || buffer.sizeBytes() >= config.defaults.batch.maxBufferedBytes) {
                flushBuffer();
            }
        });
    }

    private void runMySql(SyncConfig.ConnectionConfig connection, Map<String, TableMapping> byKey,
                          Set<TableMapping> forcedSnapshots, boolean resync)
            throws Exception {
        TableRouter dynamicRouter = new TableRouter(config, connection, targetConfig, job, target.catalog());
        MySqlDdlApplier ddlApplier = new MySqlDdlApplier(mappings, byKey, writer,
                (schema, table) -> {
                    try (Connection sourceConnection = SourceConnections.open(connection)) {
                        return dynamicRouter.resolveOne(sourceConnection, schema, table);
                    }
                }, logger);
        mysqlSource = new MySqlSource(connection, job, mappings, config.defaults.reconnect,
                this::flushBuffer, this::flushBuffer, ddlApplier, this::recordFailedDdl, logger);
        MySqlSource.Prepared prepared = mysqlSource.prepare();
        SyncStateStore.Checkpoint checkpoint = stateStore.loadCheckpoint(job.name);
        Map<String, SyncStateStore.TableState> tableStates = stateStore.loadTableStates(job.name);
        TxPosition checkpointPosition = checkpoint == null
                ? TxPosition.mysql(prepared.file(), prepared.position())
                : checkpoint.toPosition();
        position = checkpointPosition;

        boolean forcedSnapshot = !forcedSnapshots.isEmpty();
        if (forcedSnapshot || (job.mode.includesSnapshot() && needsSnapshot(tableStates))) {
            transition(JobState.SNAPSHOT);
            if (resync) {
                checkpointPosition = mysqlSource.snapshotAll(job.snapshot, resyncConsumer(byKey));
                position = checkpointPosition;
                saveCheckpoint(checkpointPosition);
            } else {
                if (checkpoint == null) {
                    saveCheckpoint(checkpointPosition);
                }
                snapshotAll(byKey, tableStates, forcedSnapshots, (mapping, consumer) ->
                        mysqlSource.snapshotTable(mapping, job.snapshot, consumer));
            }
            if (job.mode == SyncConfig.JobMode.SNAPSHOT) {
                transition(JobState.COMPLETED);
                return;
            }
        }
        if (!job.mode.includesCdc()) {
            transition(JobState.COMPLETED);
            return;
        }

        transition(JobState.STREAMING);
        TxPosition start = position == null ? checkpointPosition : position;
        currentByKey = byKey;
        startFlusher();
        mysqlSource.startWal(start.binlogFile, start.binlogPosition, batch -> {
            if (stopRequested) {
                throw new InterruptedException("stopped");
            }
            buffer.add(batch);
            if (buffer.size() >= config.defaults.batch.maxBufferedEvents
                    || buffer.sizeBytes() >= config.defaults.batch.maxBufferedBytes) {
                flushBuffer();
            }
        });
    }

    private void snapshotAll(Map<String, TableMapping> byKey,
                             Map<String, SyncStateStore.TableState> tableStates,
                             SnapshotTable snapshotTable) throws Exception {
        snapshotAll(byKey, tableStates, Set.of(), snapshotTable);
    }

    private void snapshotAll(Map<String, TableMapping> byKey,
                             Map<String, SyncStateStore.TableState> tableStates,
                             Set<TableMapping> forcedSnapshots,
                             SnapshotTable snapshotTable) throws Exception {
        for (TableMapping mapping : mappings) {
            SyncStateStore.TableState tableState = tableStates.get(tableKey(mapping));
            if (!forcedSnapshots.contains(mapping) && tableState != null && tableState.snapshotDone) {
                continue;
            }
            if (stopRequested) {
                throw new InterruptedException("stopped during snapshot");
            }
            if (!writer.beginSnapshot(mapping, job.snapshot.mode)) {
                logger.info("[DBSYNCER][{}] snapshot skipped (skipIfExists) for {}", job.name,
                        mapping.source().qualifiedName());
                continue;
            }
            long rows = snapshotTable.snapshot(mapping, (ref, batch, totalRows) -> {
                TableMapping targetMapping = byKey.get((ref.sourceSchema() + "." + ref.sourceTable())
                        .toLowerCase(Locale.ROOT));
                if (targetMapping != null) {
                    writer.snapshotChunk(targetMapping, batch, totalRows);
                }
            });
            writer.finishSnapshot(mapping, rows);
            logger.info("[DBSYNCER][{}] snapshot done for {} rows={}", job.name,
                    mapping.source().qualifiedName(), rows);
        }
    }

    private SnapshotTableConsumer resyncConsumer(Map<String, TableMapping> byKey) {
        return new SnapshotTableConsumer() {
            @Override
            public void begin(TableMapping mapping) throws Exception {
                writer.beginSnapshot(mapping, job.snapshot.mode);
            }

            @Override
            public void rows(org.slackerdb.dbsyncer.source.TableMappingRef table,
                             java.util.List<java.util.Map<String, Object>> rows, long totalRows) throws Exception {
                TableMapping targetMapping = byKey.get((table.sourceSchema() + "." + table.sourceTable())
                        .toLowerCase(Locale.ROOT));
                if (targetMapping != null) {
                    writer.snapshotChunk(targetMapping, rows, totalRows);
                }
            }

            @Override
            public void end(TableMapping mapping, long totalRows) throws Exception {
                writer.finishSnapshot(mapping, totalRows);
            }
        };
    }

    private void startFlusher() {
        long interval = Math.max(100, config.defaults.batch.flushIntervalMs);
        flusher = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "dbsync-flush-" + job.name);
            thread.setDaemon(true);
            return thread;
        });
        flusher.scheduleWithFixedDelay(this::flushBufferQuietly, interval, interval, TimeUnit.MILLISECONDS);
    }

    private void stopFlusher() {
        ScheduledExecutorService current = flusher;
        flusher = null;
        if (current != null) {
            current.shutdownNow();
        }
    }

    private void flushBufferQuietly() {
        try {
            flushBuffer();
            flushFailures = 0;
        } catch (Exception e) {
            lastError = "batch flush failed: " + e.getMessage();
            logger.error("[DBSYNCER][{}] batch flush failed: {}", job.name, e.getMessage(), e);
            if (++flushFailures >= 3) {
                flushFailed = true;
                stopRequested = true;
                PostgresSource currentPg = source;
                if (currentPg != null) {
                    currentPg.stop();
                }
                MySqlSource currentMySql = mysqlSource;
                if (currentMySql != null) {
                    currentMySql.stop();
                }
                Thread currentRunner = runner;
                if (currentRunner != null) {
                    currentRunner.interrupt();
                }
                transition(JobState.PAUSED);
            }
        }
    }

    private synchronized void flushBuffer() throws Exception {
        BatchBuffer.Pending pending = buffer.take();
        if (pending == null) {
            return;
        }
        ChangeBatch combined = new ChangeBatch(pending.events(), pending.position());
        long applied;
        try {
            applied = applyBatch(combined, currentByKey);
        } catch (Exception e) {
            buffer.requeue(pending);
            throw e;
        }
        metrics.recordBatch(combined, applied);
        position = pending.position();
        if (source != null && pending.position().isPg()) {
            source.acknowledge(pending.position().lsn);
        }
    }

    private long applyBatch(ChangeBatch batch, Map<String, TableMapping> byKey) throws Exception {
        try {
            return writer.apply(job.name, batch, byKey, config.defaults.batch.maxRows);
        } catch (SQLException e) {
            if (stopRequested) {
                throw new InterruptedException("stopped");
            }
            logger.error("[DBSYNCER][{}] apply failed at {}, skipping this transaction and continuing: {}",
                    job.name, batch.position(), e.getMessage(), e);
            saveCheckpoint(batch.position());
            return 0;
        }
    }

    @FunctionalInterface
    private interface SnapshotTable {
        long snapshot(TableMapping mapping, SnapshotConsumer consumer) throws Exception;
    }

    private boolean needsSnapshot(Map<String, SyncStateStore.TableState> states) {
        for (TableMapping mapping : mappings) {
            SyncStateStore.TableState tableState = states.get(tableKey(mapping));
            if (tableState == null || !tableState.snapshotDone) {
                return true;
            }
        }
        return false;
    }

    private String tableKey(TableMapping mapping) {
        return (mapping.source().schema + "." + mapping.source().table).toLowerCase(Locale.ROOT);
    }

    private void saveCheckpoint(TxPosition checkpointPosition) throws SQLException {
        target.call(() -> {
            stateStore.saveCheckpoint(target.connection(), job.name, checkpointPosition, 0);
            return null;
        });
    }

    // ------------------------------------------------------------------ state

    private void transition(JobState next) {
        synchronized (stateLock) {
            setState(next);
            persistState();
            stateLock.notifyAll();
        }
        logger.info("[DBSYNCER][{}] state -> {}", job.name, next);
    }

    private void setState(JobState next) {
        this.state = next;
    }

    private void persistJob() {
        try {
            stateStore.upsertJob(job.name, configHash, state.name(), state.name(), job.source,
                    target.catalog(), targetConfig.schema);
        } catch (SQLException e) {
            logger.warn("[DBSYNCER][{}] cannot persist job state: {}", job.name, e.getMessage());
        }
    }

    private void persistState() {
        try {
            stateStore.updateJobState(job.name, state.name(), state.name(), lastError);
        } catch (SQLException e) {
            logger.warn("[DBSYNCER][{}] cannot persist state: {}", job.name, e.getMessage());
        }
    }

    private void markStopped() {
        try {
            stateStore.markStopped(job.name, state.name());
        } catch (SQLException e) {
            logger.warn("[DBSYNCER][{}] cannot mark stopped: {}", job.name, e.getMessage());
        }
    }

    // ------------------------------------------------------------------ status

    private void recordFailedDdl(String ddl) {
        this.lastFailedDdl = ddl;
    }

    public JSONObject status() {
        JSONObject json = new JSONObject();
        json.put("name", job.name);
        json.put("state", state.name());
        json.put("phase", state == JobState.STREAMING ? "CDC" : state.name());
        json.put("mode", job.mode.yaml);
        json.put("configHash", configHash);
        json.put("orphaned", orphaned);
        json.put("startedAt", startedAt <= 0 ? null : Instant.ofEpochMilli(startedAt).toString());
        json.put("uptimeSeconds", startedAt <= 0 ? 0 : Math.max(0, (System.currentTimeMillis() - startedAt) / 1000));
        json.put("lastError", lastError);
        json.put("lastFailedDdl", lastFailedDdl);

        JSONObject sourceJson = new JSONObject();
        sourceJson.put("name", job.source);
        SyncConfig.ConnectionConfig connection = config.connections.get(job.source);
        sourceJson.put("type", connection == null ? null : connection.type.name().toLowerCase(Locale.ROOT));
        json.put("source", sourceJson);

        JSONObject targetJson = new JSONObject();
        targetJson.put("name", job.target);
        targetJson.put("catalog", target.catalog());
        targetJson.put("schema", targetConfig.schema);
        json.put("target", targetJson);

        TxPosition current = position;
        if (current != null) {
            JSONObject checkpoint = new JSONObject();
            checkpoint.put("type", current.typeName());
            checkpoint.put("value", current.display());
            json.put("checkpoint", checkpoint);
            Long lag = null;
            try {
                if (current.isPg() && source != null) {
                    lag = source.lagBytes(current.lsn);
                } else if (!current.isPg() && mysqlSource != null) {
                    lag = mysqlSource.lagBytes(current.binlogFile, current.binlogPosition);
                }
            } catch (Exception e) {
                logger.debug("[DBSYNCER][{}] lag calculation failed: {}", job.name, e.getMessage());
            }
            if (lag != null) {
                JSONObject lagJson = new JSONObject();
                lagJson.put("bytes", lag);
                lagJson.put("updatedAt", Instant.now().toString());
                json.put("lag", lagJson);
            }
        }

        JSONObject metricsJson = new JSONObject();
        metricsJson.put("eventsRead", metrics.eventsRead.get());
        metricsJson.put("eventsApplied", metrics.eventsApplied.get());
        metricsJson.put("inserts", metrics.inserts.get());
        metricsJson.put("updates", metrics.updates.get());
        metricsJson.put("deletes", metrics.deletes.get());
        metricsJson.put("batches", metrics.batches.get());
        metricsJson.put("lastCommitAt", metrics.lastCommitAt <= 0 ? null
                : Instant.ofEpochMilli(metrics.lastCommitAt).toString());
        json.put("metrics", metricsJson);

        JSONArray tables = new JSONArray();
        try {
            Map<String, SyncStateStore.TableState> states = stateStore.loadTableStates(job.name);
            for (TableMapping mapping : mappings) {
                JSONObject table = new JSONObject();
                table.put("source", mapping.source().qualifiedName());
                table.put("target", mapping.target().schema + "." + mapping.target().table);
                SyncStateStore.TableState tableState = states.get(tableKey(mapping));
                table.put("snapshotDone", tableState != null && tableState.snapshotDone);
                table.put("snapshotRows", tableState == null ? 0 : tableState.snapshotRows);
                table.put("lastOp", tableState == null ? null : tableState.lastOp);
                tables.add(table);
            }
        } catch (SQLException e) {
            json.put("tableError", e.getMessage());
        }
        json.put("tables", tables);
        return json;
    }

    public String fingerprint() {
        return ConfigFingerprint.of(config, job);
    }
}
