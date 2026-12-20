package org.slackerdb.dbsyncer.engine;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.slackerdb.dbsyncer.config.SyncConfig;
import org.slackerdb.dbsyncer.model.ChangeBatch;
import org.slackerdb.dbsyncer.model.DdlAction;
import org.slackerdb.dbsyncer.model.SyncPauseException;
import org.slackerdb.dbsyncer.model.SourceTable;
import org.slackerdb.dbsyncer.model.SpillableEventList;
import org.slackerdb.dbsyncer.model.TableMapping;
import org.slackerdb.dbsyncer.model.TargetTable;
import org.slackerdb.dbsyncer.model.TxPosition;
import org.slackerdb.dbsyncer.source.SnapshotTableConsumer;
import org.slackerdb.dbsyncer.source.SourceConnections;
import org.slackerdb.dbsyncer.source.TableMappingRef;
import org.slackerdb.dbsyncer.source.mysql.MySqlDdlApplier;
import org.slackerdb.dbsyncer.source.mysql.MySqlSource;
import org.slackerdb.dbsyncer.source.postgres.PgSchemaCheck;
import org.slackerdb.dbsyncer.source.postgres.PostgresSource;
import org.slackerdb.dbsyncer.state.SyncStateStore;
import org.slackerdb.dbsyncer.target.DuckDbDdlGenerator;
import org.slackerdb.dbsyncer.target.DuckDbTarget;
import org.slackerdb.dbsyncer.target.DuckDbWriter;
import org.slackerdb.dbsyncer.target.TableRouter;
import org.slf4j.Logger;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 单作业运行时：状态机、表映射解析、快照、CDC 读取、攒批 flush、检查点与错误处理。
 *
 * <p>线程模型：一个 runner 线程负责快照与源读取，一个定时 flusher 线程负责攒批写入，
 * 目标写入统一交给 {@link DuckDbTarget} 的单写线程。</p>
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
    /** 目标 flush 互斥：DDL 期间由源线程持有，暂停 flush 线程。 */
    private final ReentrantLock flushLock = new ReentrantLock();

    private volatile JobState state = JobState.STOPPED;
    private volatile String lastError;
    private volatile String lastFailedDdl;
    private volatile boolean resyncRequested;
    private volatile Map<String, TableMapping> currentByKey;
    private volatile ScheduledExecutorService flusher;
    private final BatchBuffer buffer = new BatchBuffer();
    /** 正在写入的那一批里最早事务的源库提交时间；lag 秒数要把"已取出、未提交"的批次算进去。 */
    private volatile long inFlightSourceTime;
    private volatile boolean flushFailed;
    private volatile boolean stopRequested;
    private volatile boolean orphaned;
    /** 节点降级：停下来但不写任何状态，见 {@link #abandon(long)}。 */
    private volatile boolean abandoned;
    private volatile TxPosition position;
    private volatile long startedAt;
    private volatile String runId;
    private volatile long completedAt;

    private volatile Thread runner;
    private volatile PostgresSource source;
    private volatile MySqlSource mysqlSource;
    private volatile List<TableMapping> mappings = List.of();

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

    public String configHash() {
        return configHash;
    }

    public void cleanupReplication() {
        PostgresSource.cleanupReplication(job, config.connections.get(job.source), logger);
    }

    public void markOrphaned() {
        this.orphaned = true;
    }

    /** 被删掉的作业重新回到配置里时解除 orphan，否则它永远不能 start。 */
    public void clearOrphaned() {
        this.orphaned = false;
    }

    /** 仅对未运行的作业替换定义（reload 时使用）。 */
    public void replaceDefinition(SyncConfig config, SyncConfig.JobConfig job, String configHash) {
        this.config = config;
        this.job = job;
        this.targetConfig = config.targets.get(job.target);
        this.configHash = configHash;
        this.orphaned = false;
        // 上一次运行的临时状态（映射、错误、计时、计数）都属于旧定义，必须清掉，
        // 否则 /jobs 会显示已经不存在于新定义里的表或旧的失败原因。
        this.mappings = List.of();
        this.currentByKey = null;
        this.lastFailedDdl = null;
        this.lastError = null;
        this.startedAt = 0;
        this.completedAt = 0;
        this.metrics.reset();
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
            // 上一轮 runner 的 finally 还没跑完时再起一轮会出现两个线程共享同一组字段。
            if (runner != null && runner.isAlive()) {
                throw new IllegalStateException("job is still finishing the previous run; retry later");
            }
            stopRequested = false;
            lastError = null;
            resyncRequested = resync;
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

    /**
     * 节点失去集群写者身份时停下作业：不做最后一次 flush，不写作业状态、运行记录和停止标记。
     *
     * <p>本节点的写入已被 fence；湖里的作业保持运行态，新主节点从检查点续传。内存里的批次丢弃，
     * 检查点没有推进，所以续传会重放它们。</p>
     */
    public JobState abandon(long timeoutMs) {
        abandoned = true;
        return stop(true, timeoutMs);
    }

    public JobState stop(boolean wait, long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(abandoned ? 100 : 1000, timeoutMs);
        JobState result = stopAndWaitForState(wait, deadline);
        // 状态在 run() 的 catch 里就变成 STOPPED，finally 里还要做最后一次 flush、写运行记录和停止状态；
        // 等线程真正结束再返回，否则调用方（模块关闭）关掉目标连接后，这些写入会失败
        // （"cannot mark stopped: Connection was closed"），重启后作业被当成中断而标成 FAILED。
        // 必须在 stateLock 之外 join：finally 里的 transition() 也要拿这把锁。
        Thread thread = runner;
        if (wait && thread != null && thread != Thread.currentThread()) {
            try {
                thread.join(Math.max(1, deadline - System.currentTimeMillis()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return wait ? state : result;
    }

    private JobState stopAndWaitForState(boolean wait, long deadline) {
        synchronized (stateLock) {
            if (state == JobState.STOPPED && runner == null) {
                return state;
            }
            if (state.isTerminal()) {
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
            if (!flushFailed && !abandoned) {
                flushBufferQuietly();
                if (current != null && (state == JobState.STREAMING || state == JobState.STOPPING)) {
                    // 驱动在最后一个周期里自己确认出去的位置也写进检查点，正常停止后重启不会误报"槽在检查点之前"
                    advanceIdlePosition(current);
                }
            }
            if (state != JobState.PAUSED && state != JobState.FAILED && state != JobState.COMPLETED) {
                transition(JobState.STOPPED);
            }
            if (orphaned && !abandoned) {
                cleanupReplication();
            }
            completedAt = System.currentTimeMillis();
            if (!abandoned) {
                try {
                    stateStore.finishRun(runId, state.name(), lastError,
                            metrics.eventsRead.get(), metrics.eventsApplied.get());
                } catch (SQLException e) {
                    logger.warn("[DBSYNCER][{}] cannot finish run record: {}", job.name, e.getMessage());
                }
            }
            markStopped();
        }
    }

    // ------------------------------------------------------------------ 启动流程

    private void runJob() throws Exception {
        logger.info("[DBSYNCER][{}] starting (source={}, target={}, mode={})",
                job.name, job.source, job.target, job.mode.yaml);
        SyncConfig.ConnectionConfig connection = config.connections.get(job.source);
        if (connection == null) {
            throw new IllegalStateException("unknown source connection [" + job.source + "]");
        }
        boolean snapshotMode = job.mode.includesSnapshot();
        SyncStateStore.Checkpoint startupCheckpoint = stateStore.loadCheckpoint(job.name);
        boolean requestedResync = resyncRequested || startupCheckpoint == null;
        resyncRequested = false;
        if (requestedResync) {
            // Clear before mapping resolution: a failed resync leaves no checkpoint,
            // so the next start retries resync automatically.
            clearState();
        }
        List<TableMapping> liveMappings;
        try (Connection sourceConnection = SourceConnections.open(connection)) {
            TableRouter router = new TableRouter(config, connection, targetConfig, job, target.catalog());
            liveMappings = router.resolve(sourceConnection);
            mappings = liveMappings;
            if (connection.type == SyncConfig.SourceType.MYSQL && !requestedResync) {
                mappings = withCheckpointLayouts(router, liveMappings);
            } else if (connection.type == SyncConfig.SourceType.POSTGRES && !requestedResync) {
                mappings = withPostgresCheckpointLayouts(router, liveMappings);
            }
        }

        Map<String, TableMapping> byKey = new ConcurrentHashMap<>();
        List<TableMapping> active = new ArrayList<>();

        Map<String, SyncStateStore.TableState> startupStates = stateStore.loadTableStates(job.name);
        // 只支持整作业 resync：任何"需要快照"的情形（显式 resync、无检查点、有表状态缺失/未完成）
        // 都清检查点并重建全部目标表。不做逐表补快照——那会与重放重叠，而 INSERT 是 append，
        // 重叠的 INSERT 会撞主键。
        boolean resync = snapshotMode && (requestedResync || needsSnapshot(startupStates));
        if (!resync && snapshotMode) {
            for (TableMapping mapping : mappings) {
                boolean missing = target.call(() -> !DuckDbDdlGenerator.tableExists(
                        target.connection(), mapping.target().catalog, mapping.target().schema,
                        mapping.target().table));
                if (missing) {
                    logger.info("[DBSYNCER][{}] target {} does not exist; full resync required",
                            job.name, mapping.target().qualifiedName());
                    resync = true;
                    break;
                }
            }
        }
        logger.info("[DBSYNCER][{}] resync decision: requested={}, checkpoint={}, states={}, resync={}",
                job.name, requestedResync, startupCheckpoint != null, startupStates.size(), resync);
        if (resync) {
            clearState();
            logger.info("[DBSYNCER][{}] resync: clearing checkpoint and rebuilding all target tables",
                    job.name);
            // resync 从当前时刻重新快照：用源库当前结构（检查点结构里可能有已被删除的表）。
            mappings = liveMappings;
            active.addAll(mappings);
        } else {
            if (connection.type == SyncConfig.SourceType.POSTGRES && job.mode.includesCdc()) {
                checkPostgresCheckpointSchema(connection);
            }
            for (TableMapping mapping : mappings) {
                SchemaCheck check = target.call(() -> {
                    Connection targetConnection = target.connection();
                    if (!DuckDbDdlGenerator.tableExists(targetConnection,
                            mapping.target().catalog, mapping.target().schema, mapping.target().table)) {
                        return new SchemaCheck(true, List.of("table missing"));
                    }
                    return new SchemaCheck(false, schemaDifferences(targetConnection, mapping.target()));
                });
                if (check.missing()) {
                    // 只有 cdc 模式会走到这里（snapshot 模式已在上面升级为整作业 resync）。
                    logger.info("[DBSYNCER][{}] target {} does not exist, creating it empty for CDC",
                            job.name, mapping.target().qualifiedName());
                    active.add(mapping);
                } else if (!check.differences().isEmpty()) {
                    if (connection.type == SyncConfig.SourceType.POSTGRES) {
                        // 放弃这张表会让检查点越过它之后的变更（PG 的流里没有 DDL，事后补不回来）。
                        throw new SyncPauseException("target " + mapping.target().qualifiedName()
                                + " does not match the source table " + mapping.source().qualifiedName() + ": "
                                + String.join("; ", check.differences()) + ". Changes for it cannot be applied"
                                + " without losing data. Run resync for the job.");
                    }
                    logger.warn("[DBSYNCER][{}] target schema mismatch for {}: {}; table abandoned for this run",
                            job.name, mapping.target().qualifiedName(),
                            String.join("; ", check.differences()));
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
            runPostgres(connection, byKey, resync);
        } else {
            runMySql(connection, byKey, resync);
        }
    }

    private record SchemaCheck(boolean missing, List<String> differences) {
    }

    /** 列/类型 + 主键都要一致，否则写入的定位假设不成立。 */
    private static List<String> schemaDifferences(Connection connection, TargetTable table)
            throws SQLException {
        List<String> differences = new ArrayList<>(
                DuckDbDdlGenerator.schemaMismatch(connection, table));
        differences.addAll(DuckDbDdlGenerator.primaryKeyMismatch(connection, table));
        return differences;
    }

    private void runPostgres(SyncConfig.ConnectionConfig connection, Map<String, TableMapping> byKey,
                             boolean resync) throws Exception {
        SyncStateStore.Checkpoint checkpoint = stateStore.loadCheckpoint(job.name);
        source = new PostgresSource(connection, job, mappings, config.defaults.reconnect,
                this::flushBuffer, config.defaults.batch.maxBufferedBytes, logger);
        PostgresSource.Prepared prepared = source.prepare(
                checkpoint == null ? 0 : checkpoint.toPosition().lsn);
        TxPosition checkpointPosition = checkpoint == null
                ? TxPosition.pg(prepared.startLsn())
                : checkpoint.toPosition();
        position = checkpointPosition;

        if (resync) {
            transition(JobState.SNAPSHOT);
            long snapshotLsn = source.snapshotAll(job.snapshot, resyncConsumer(byKey));
            checkpointPosition = TxPosition.pg(snapshotLsn);
            position = checkpointPosition;
            saveCheckpoint(checkpointPosition);
            if (job.mode == SyncConfig.JobMode.SNAPSHOT) {
                transition(JobState.COMPLETED);
                return;
            }
        }
        if (!job.mode.includesCdc()) {
            transition(JobState.COMPLETED);
            return;
        }

        // 记下这一刻的源表结构（resync 后为快照时的结构；续传时已与检查点时刻的结构比对过，二者一致）。
        // 之后发现与它不同（Relation 消息、周期比对、下次启动比对）就暂停，见 PostgresSource.validateRelation。
        writer.saveSourceLayouts(job.name, mappings, configHash);
        transition(JobState.STREAMING);
        long startLsn = checkpointPosition.lsn;
        if (startLsn <= 0) {
            startLsn = prepared.startLsn();
        }
        currentByKey = byKey;
        startFlusher();
        long schemaCheck = source.schemaCheckIntervalMs();
        if (schemaCheck > 0) {
            PostgresSource current = source;
            flusher.scheduleWithFixedDelay(current::checkSourceSchema, schemaCheck, schemaCheck,
                    TimeUnit.MILLISECONDS);
        }
        PostgresSource reader = source;
        flusher.scheduleWithFixedDelay(() -> advanceIdlePosition(reader), reader.idleAdvanceIntervalMs(),
                reader.idleAdvanceIntervalMs(), TimeUnit.MILLISECONDS);
        TableRouter schemaRouter = new TableRouter(config, connection, targetConfig, job, target.catalog());
        source.startWal(startLsn, this::acceptBatch,
                (transaction, changes, at) -> followPostgresSchema(connection, schemaRouter, transaction, changes, at));
    }

    private void runMySql(SyncConfig.ConnectionConfig connection, Map<String, TableMapping> byKey,
                          boolean resync) throws Exception {
        TableRouter dynamicRouter = new TableRouter(config, connection, targetConfig, job, target.catalog());
        MySqlDdlApplier ddlApplier = new MySqlDdlApplier(mappings, byKey, writer,
                new MySqlDdlApplier.MappingFactory() {
                    @Override
                    public TableMapping create(String schema, String table) throws Exception {
                        try (Connection sourceConnection = SourceConnections.open(connection)) {
                            return dynamicRouter.resolveOne(sourceConnection, schema, table);
                        }
                    }

                    @Override
                    public TableMapping create(SourceTable layout) throws Exception {
                        return dynamicRouter.mappingFor(layout);
                    }

                    @Override
                    public String databaseCharset(String schema) throws Exception {
                        try (Connection sourceConnection = SourceConnections.open(connection);
                             var statement = sourceConnection.prepareStatement("SELECT default_character_set_name"
                                     + " FROM information_schema.schemata WHERE schema_name = ?")) {
                            statement.setString(1, schema);
                            try (var rs = statement.executeQuery()) {
                                return rs.next() ? rs.getString(1) : null;
                            }
                        }
                    }
                }, logger);
        mysqlSource = new MySqlSource(connection, job, mappings, config.defaults.reconnect,
                this::flushBuffer, this::applyDdl, ddlApplier, this::recordFailedDdl,
                config.defaults.batch.maxBufferedBytes, logger);
        MySqlSource.Prepared prepared = mysqlSource.prepare();
        SyncStateStore.Checkpoint checkpoint = stateStore.loadCheckpoint(job.name);
        // 续传前先确认检查点在当前源库上仍然有效（binlog 未清理、没换源库、GTID 能接上）。
        TxPosition checkpointPosition = checkpoint == null
                ? prepared.position()
                : mysqlSource.resume(checkpoint.toPosition());
        position = checkpointPosition;

        if (resync) {
            transition(JobState.SNAPSHOT);
            checkpointPosition = mysqlSource.snapshotAll(job.snapshot, resyncConsumer(byKey));
            position = checkpointPosition;
            saveCheckpoint(checkpointPosition);
            if (job.mode == SyncConfig.JobMode.SNAPSHOT) {
                transition(JobState.COMPLETED);
                return;
            }
        }
        if (!job.mode.includesCdc()) {
            transition(JobState.COMPLETED);
            return;
        }

        // 记下这一刻的源表结构（resync 后为快照时的结构；续传时就是检查点时刻的结构）。
        writer.saveSourceLayouts(job.name, mappings, configHash);
        transition(JobState.STREAMING);
        TxPosition start = position == null ? checkpointPosition : position;
        currentByKey = byKey;
        startFlusher();
        mysqlSource.startWal(start, this::acceptBatch);
    }

    /** 源端读完一个事务（MySQL 与 PostgreSQL 共用）。 */
    private void acceptBatch(ChangeBatch batch) throws Exception {
        boolean large = batch.events() instanceof SpillableEventList spillable && spillable.spilled();
        if (stopRequested) {
            if (large) {
                // 还没交给缓冲：这里不删，临时文件就留到进程退出
                ((SpillableEventList) batch.events()).close();
            }
            throw new InterruptedException("stopped");
        }
        if (large) {
            // 大事务单独成批：先提交之前攒的，再把它（不复制）写进目标。
            flushBuffer();
            buffer.addLarge(batch);
            flushBuffer();
            return;
        }
        buffer.add(batch);
        if (buffer.size() >= config.defaults.batch.maxBufferedEvents
                || buffer.sizeBytes() >= config.defaults.batch.maxBufferedBytes) {
            flushBuffer();
        }
    }

    // ------------------------------------------------------------------ 快照

    /** resync 快照：源端在同一个一致性事务内逐表回调。 */
    private SnapshotTableConsumer resyncConsumer(Map<String, TableMapping> byKey) {
        return new SnapshotTableConsumer() {
            /** 当前表是否命中 skipIfExists；逐表顺序回调，因此可以是普通字段。 */
            private boolean skipped;

            @Override
            public void begin(TableMappingRef table) throws Exception {
                TableMapping mapping = require(byKey, table);
                skipped = !writer.beginSnapshot(mapping, job.snapshot.mode);
                if (skipped) {
                    logger.info("[DBSYNCER][{}] snapshot skipped (skipIfExists) for {}", job.name,
                            mapping.source().qualifiedName());
                }
            }

            @Override
            public void rows(TableMappingRef table, List<Map<String, Object>> rows, long totalRows)
                    throws Exception {
                if (!skipped) {
                    writer.snapshotChunk(require(byKey, table), rows, totalRows);
                }
            }

            @Override
            public void end(TableMappingRef table, long totalRows) throws Exception {
                if (!skipped) {
                    writer.finishSnapshot(require(byKey, table), totalRows);
                }
            }
        };
    }

    private static TableMapping require(Map<String, TableMapping> byKey, TableMappingRef table) {
        TableMapping mapping = byKey.get(keyOf(table));
        if (mapping == null) {
            throw new IllegalStateException("no target mapping for source table " + table);
        }
        return mapping;
    }

    private static String keyOf(TableMappingRef table) {
        return (table.sourceSchema() + "." + table.sourceTable()).toLowerCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------ 攒批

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

    /**
     * PG 源库空闲时把检查点和槽推进到 keepalive 的位置（见 {@link PostgresSource#idleReceivedLsn}），
     * 并让检查点跟上驱动自己确认出去的位置（{@link PostgresSource#driverFlushedLsn}）。
     * 先取位置、再写出缓冲：这个位置之前提交的事务都已在缓冲里，先写进目标，检查点不会越过没写入的事务。
     */
    private void advanceIdlePosition(PostgresSource reader) {
        // keepalive 推进的接收位置（要我们确认），或驱动已经自己确认出去的位置（要检查点跟上），取大的
        long lsn = Math.max(reader.idleReceivedLsn(), reader.driverFlushedLsn());
        TxPosition known = position;
        if (lsn <= 0 || (known != null && known.isPg() && lsn <= known.lsn)) {
            return;
        }
        flushLock.lock();
        try {
            flushBuffer();
            TxPosition current = position;
            if (current != null && current.isPg() && lsn <= current.lsn) {
                return;
            }
            TxPosition idle = TxPosition.pg(lsn);
            saveCheckpoint(idle);
            position = idle;
            reader.acknowledge(lsn);
        } catch (SyncPauseException e) {
            logger.warn("[DBSYNCER][{}] flush paused: {}", job.name, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            logger.warn("[DBSYNCER][{}] cannot advance the idle position: {}", job.name, e.getMessage());
        } finally {
            flushLock.unlock();
        }
    }

    private void flushBufferQuietly() {
        try {
            flushBuffer();
        } catch (SyncPauseException e) {
            // 暂停流程已经在 flushBuffer 内完成（源已停、状态已置 PAUSED）。
            logger.warn("[DBSYNCER][{}] flush paused: {}", job.name, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            lastError = "batch flush failed: " + e.getMessage();
            logger.error("[DBSYNCER][{}] batch flush failed: {}", job.name, e.getMessage(), e);
        }
    }

    /**
     * 取出缓冲批次并写入目标。
     *
     * <p>整批失败时**不推进检查点**：先按 {@code batch.maxAttempts} 重试同一批（{@code writer.apply}
     * 失败会整批回滚，所以重试是安全的）；重试用尽后清空内存缓冲、停止源、置 {@code PAUSED}，
     * 由操作者修复后重新 start —— 重启会从上一个成功提交的检查点重放，不会丢数据。</p>
     */
    private void flushBuffer() throws Exception {
        flushLock.lock();
        try {
            BatchBuffer.Pending pending = buffer.take();
            if (pending == null) {
                return;
            }
            if (pending.events().isEmpty()) {
                // 只有与本作业无关的事务：写一次只含位点的检查点（G1），PG 同时 ACK，让源端可以回收日志。
                saveCheckpoint(pending.position());
                position = pending.position();
                if (source != null && pending.position().isPg()) {
                    source.acknowledge(pending.position().lsn);
                }
                return;
            }
            ChangeBatch combined = new ChangeBatch(pending.events(), pending.position());
            inFlightSourceTime = pending.oldestSourceTime();
            long applied;
            try {
                applied = applyBatchWithRetry(combined);
                metrics.recordBatch(combined, applied);
            } finally {
                inFlightSourceTime = 0;
                if (pending.events() instanceof SpillableEventList spilled) {
                    spilled.close();
                }
            }
            position = pending.position();
            if (source != null && pending.position().isPg()) {
                source.acknowledge(pending.position().lsn);
            }
        } finally {
            flushLock.unlock();
        }
    }

    /**
     * 写入一批，失败按 SQLSTATE 处理（内嵌 DuckDB 的异常没有 SQLSTATE，由宿主按消息映射，见 {@code DuckDbHost}）：
     *
     * <ul>
     *   <li>{@code 25006}：另一个节点成了写者，本节点的写入被 fence、什么都没写，节点随即降级。重试没有意义：
     *       作业停下，不写状态，新主节点从检查点续传（{@link #abandon(long)}）；</li>
     *   <li>{@code 40003}：提交已经发出但结果未知，可能已经生效。不能直接重写——INSERT 是 append，重写会多出
     *       一份。之后每次重试前先读检查点：已经是这一批的位点，说明提交生效了，直接成功；</li>
     *   <li>{@link DuckDbWriter.MissingRowException}：目标缺行，重试结果相同，直接暂停；</li>
     *   <li>其他（{@code 40001} 冲突、{@code 08xxx}/{@code 57P03} 连接与服务不可用等）：整批已回滚，
     *       按 {@code batch.maxAttempts} 重试同一批。</li>
     * </ul>
     */
    private long applyBatchWithRetry(ChangeBatch batch) throws Exception {
        int maxAttempts = Math.max(1, config.defaults.batch.maxAttempts);
        long retryInterval = Math.max(0, config.defaults.batch.retryIntervalMs);
        boolean outcomeUnknown = false;
        for (int attempt = 1; ; attempt++) {
            if (stopRequested) {
                throw new InterruptedException("stopped");
            }
            try {
                if (outcomeUnknown && committed(batch.position())) {
                    logger.info("[DBSYNCER][{}] the commit of the batch at {} whose outcome was unknown took effect;"
                            + " not applying it again", job.name, batch.position());
                    return batch.events().size();
                }
                return writer.apply(job.name, batch, currentByKey, config.defaults.batch.maxRows,
                        job.mode.includesSnapshot());
            } catch (SQLException e) {
                if (stopRequested) {
                    throw new InterruptedException("stopped");
                }
                String sqlState = target.sqlState(e);
                if ("25006".equals(sqlState)) {
                    logger.warn("[DBSYNCER][{}] this node is no longer the cluster writer ({}); stopping without"
                            + " writing state, the new primary resumes from the checkpoint", job.name, e.getMessage());
                    abandoned = true;
                    stopRequested = true;
                    buffer.clear();
                    throw new InterruptedException("fenced: " + e.getMessage());
                }
                if ("40003".equals(sqlState)) {
                    outcomeUnknown = true;
                }
                lastError = "batch apply failed (" + attempt + "/" + maxAttempts + "): " + e.getMessage();
                if (attempt >= maxAttempts || e instanceof DuckDbWriter.MissingRowException) {
                    logger.error("[DBSYNCER][{}] batch apply failed at {} after {} attempt(s); "
                                    + "checkpoint NOT advanced, pausing job: {}",
                            job.name, batch.position(), attempt, e.getMessage(), e);
                    pauseAfterApplyFailure();
                    throw new SyncPauseException("batch apply failed after " + attempt
                            + " attempt(s) at " + batch.position() + ": " + e.getMessage());
                }
                logger.warn("[DBSYNCER][{}] batch apply failed at {} ({}/{}, SQLSTATE {}): {}; retrying in {} ms",
                        job.name, batch.position(), attempt, maxAttempts, sqlState, e.getMessage(), retryInterval);
                if (!sleepRetry(retryInterval)) {
                    throw new InterruptedException("stopped");
                }
            }
        }
    }

    /** 湖里的检查点是否已经是 {@code position}（结果未知的提交是否生效了）。读失败按异常处理，下一次重试再读。 */
    private boolean committed(TxPosition position) throws SQLException {
        SyncStateStore.Checkpoint checkpoint = stateStore.loadCheckpoint(job.name);
        return checkpoint != null && position.equals(checkpoint.toPosition());
    }

    /**
     * 写入持续失败：停读源、丢弃内存缓冲（检查点未推进，重启后重放），进入 PAUSED。
     */
    private void pauseAfterApplyFailure() {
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
        buffer.clear();
        Thread currentRunner = runner;
        if (currentRunner != null && currentRunner != Thread.currentThread()) {
            currentRunner.interrupt();
        }
        transition(JobState.PAUSED);
    }

    private boolean sleepRetry(long millis) {
        long remaining = millis;
        while (remaining > 0) {
            if (stopRequested) {
                return false;
            }
            long chunk = Math.min(remaining, 200);
            try {
                Thread.sleep(chunk);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            remaining -= chunk;
        }
        return !stopRequested;
    }

    /**
     * MySQL 续传：表结构用检查点时刻保存的（{@code v$dbsync_schema}），而不是源库当前的。
     *
     * <p>作业停止期间源库执行的 DDL 还在 binlog 里，续传时会按顺序重放；在那之前的行事件是旧结构，
     * 目标表也还是旧结构。按源库当前结构解码和校验，会把这些行解错，或者判定"目标结构不一致"放弃该表。</p>
     *
     * <ul>
     *   <li>有保存结构的表：用保存的结构建映射；停机期间被删除/改名的表也保留，等重放的 DDL 处理；</li>
     *   <li>没有保存结构、目标表也不存在、且作业配置没变的表：停机期间新建或改名而来，
     *       先不纳入，由重放的 {@code CREATE TABLE}/{@code RENAME TABLE} 加入（否则 snapshot 模式会因
     *       "目标表缺失"整作业 resync）；</li>
     *   <li>其他没有保存结构的表（升级前的状态、新加入规则的表、被放弃过的表）：用源库当前结构，
     *       之后的校验照旧。</li>
     * </ul>
     */
    private List<TableMapping> withCheckpointLayouts(TableRouter router, List<TableMapping> live) throws Exception {
        SyncStateStore.SourceLayouts saved = stateStore.loadSourceLayouts(job.name);
        Map<String, SourceTable> layouts = saved.tables();
        if (layouts.isEmpty()) {
            return live;
        }
        boolean configUnchanged = configHash.equals(saved.configHash());
        List<TableMapping> result = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (TableMapping mapping : live) {
            SourceTable layout = layouts.get(mapping.sourceKey());
            TableMapping chosen;
            if (layout != null) {
                chosen = router.mappingFor(layout);
            } else if (configUnchanged && !targetExists(mapping)) {
                logger.info("[DBSYNCER][{}] {} appeared after the checkpoint; the replayed binlog DDL adds it",
                        job.name, mapping.source().qualifiedName());
                chosen = null;
            } else {
                chosen = mapping;
            }
            if (chosen != null) {
                result.add(chosen);
                seen.add(chosen.sourceKey());
            }
        }
        for (Map.Entry<String, SourceTable> entry : layouts.entrySet()) {
            if (seen.contains(entry.getKey())) {
                continue;
            }
            TableMapping gone = router.mappingFor(entry.getValue());
            if (gone != null) {
                logger.info("[DBSYNCER][{}] {} is no longer on the source; keeping its checkpoint layout until"
                        + " the binlog DDL that removed it is replayed", job.name, entry.getValue().qualifiedName());
                result.add(gone);
            }
        }
        return result;
    }

    /**
     * PG 续传按检查点时刻的源表结构（{@code v$dbsync_schema}）：从检查点重放的 WAL 里，DDL 之前的行事件是旧结构，
     * 目标表也还是旧结构。停机期间的结构变化由读线程连上后跟随（Relation 消息、或比对目录后写标记消息）。
     * 没有保存结构的表（旧版本留下的检查点、新加入规则的表）用源库当前结构。
     */
    private List<TableMapping> withPostgresCheckpointLayouts(TableRouter router, List<TableMapping> live)
            throws Exception {
        Map<String, SourceTable> layouts = stateStore.loadSourceLayouts(job.name).tables();
        if (layouts.isEmpty()) {
            logger.info("[DBSYNCER][{}] no saved source layouts (checkpoint from an earlier version);"
                    + " schema changes made before this start cannot be detected", job.name);
            return live;
        }
        List<TableMapping> result = new ArrayList<>();
        for (TableMapping mapping : live) {
            SourceTable layout = layouts.get(mapping.sourceKey());
            TableMapping chosen = layout == null ? null : router.mappingFor(layout);
            result.add(chosen == null ? mapping : chosen);
        }
        return result;
    }

    /**
     * PG 续传前：检查点之后有跟随不了的结构变化（删表、改表名、主键变化）就暂停，要求 resync。
     * 作业配置改过、已经不在作业里的表不比。
     */
    private void checkPostgresCheckpointSchema(SyncConfig.ConnectionConfig connection) throws Exception {
        SyncStateStore.SourceLayouts saved = stateStore.loadSourceLayouts(job.name);
        if (saved.tables().isEmpty()) {
            return;
        }
        boolean configUnchanged = configHash.equals(saved.configHash());
        java.util.Set<String> active = new java.util.HashSet<>();
        for (TableMapping mapping : mappings) {
            active.add(mapping.sourceKey());
        }
        List<SourceTable> layouts = new ArrayList<>();
        for (Map.Entry<String, SourceTable> entry : saved.tables().entrySet()) {
            if (configUnchanged || active.contains(entry.getKey())) {
                layouts.add(entry.getValue());
            }
        }
        List<String> unfollowable;
        try (Connection sourceConnection = SourceConnections.open(connection)) {
            unfollowable = PostgresSource.unfollowableCheckpointChanges(sourceConnection, layouts);
        }
        if (!unfollowable.isEmpty()) {
            throw new SyncPauseException(PgSchemaCheck.pauseMessage(String.join(", ",
                    unfollowable.stream().map(d -> d.substring(0, d.indexOf(':'))).distinct().toList()),
                    unfollowable, "after the checkpoint"));
        }
    }

    /**
     * 跟随 PG 源表结构变化（{@link PostgresSource.SchemaFollower}）：独占 flush，先写完之前的事务；
     * 再在一个目标事务里改目标表、写入带变化的事务、按主键回填、保存新结构和检查点；成功后才换掉内存里的映射。
     *
     * <p>回填读的是源库当前值。为什么收敛：DDL 之后这张表的每个行事件都带整行新结构的值，会覆盖回填值；
     * 之后没再被改过的行，回填读到的就是它的最终值。回填时源库已删的行目标里还在（稍后流里的 DELETE 删掉它），
     * 源库新插入的行目标里还没有（UPDATE 改不到，稍后流里的 INSERT 写入整行）。</p>
     */
    private boolean followPostgresSchema(SyncConfig.ConnectionConfig connection, TableRouter router,
                                         ChangeBatch transaction, List<PostgresSource.SchemaChange> changes,
                                         TxPosition at) throws Exception {
        try {
            if (stopRequested) {
                throw new InterruptedException("stopped");
            }
            flushLock.lock();
            try {
                flushBuffer();
                Map<String, TableMapping> nextByKey = new ConcurrentHashMap<>(currentByKey);
                List<PostgresSchemaPlan> plans = new ArrayList<>();
                long applied;
                long[] backfilled;
                try (Connection sourceConnection = SourceConnections.open(connection)) {
                    for (PostgresSource.SchemaChange change : changes) {
                        TableMapping before = currentByKey.get(change.tableKey());
                        if (before == null) {
                            continue;
                        }
                        PostgresSchemaPlan plan = PostgresSchemaPlan.plan(router, sourceConnection, before, change);
                        if (plan == PostgresSchemaPlan.RETRY) {
                            return false;
                        }
                        if (plan != null) {
                            plans.add(plan);
                            nextByKey.put(change.tableKey(), plan.after);
                        }
                    }
                    if (plans.isEmpty() && transaction == null) {
                        return true;
                    }
                    List<TableMapping> nextMappings = new ArrayList<>();
                    for (TableMapping mapping : mappings) {
                        nextMappings.add(nextByKey.getOrDefault(mapping.sourceKey(), mapping));
                    }
                    backfilled = new long[plans.size()];
                    applied = writer.applySchemaChange(job.name, transaction, nextByKey, at,
                            config.defaults.batch.maxRows, job.mode.includesSnapshot(),
                            () -> {
                                for (PostgresSchemaPlan plan : plans) {
                                    for (String column : plan.dropColumns) {
                                        writer.dropColumn(plan.after, column);
                                    }
                                    for (TargetTable.TargetColumn column : plan.addColumns) {
                                        writer.addColumn(plan.after, column);
                                    }
                                    for (TargetTable.TargetColumn column : plan.alterColumns) {
                                        writer.alterColumnType(plan.after, column.name(), column.duckType());
                                    }
                                }
                            },
                            () -> {
                                for (int i = 0; i < plans.size(); i++) {
                                    PostgresSchemaPlan plan = plans.get(i);
                                    if (plan.readColumns.isEmpty()) {
                                        continue;
                                    }
                                    long[] updated = {0};
                                    source.readColumns(sourceConnection, plan.after, plan.readColumns, job.snapshot,
                                            (table, rows, total) -> {
                                                List<Map<String, Object>> targetRows = new ArrayList<>(rows.size());
                                                for (Map<String, Object> row : rows) {
                                                    targetRows.add(plan.after.mapRow(row, false));
                                                }
                                                updated[0] += writer.backfill(plan.after, plan.backfillColumns,
                                                        targetRows);
                                            });
                                    backfilled[i] = updated[0];
                                }
                                writer.saveSourceLayouts(job.name, nextMappings);
                            });
                }
                for (PostgresSchemaPlan plan : plans) {
                    currentByKey.put(plan.after.sourceKey(), plan.after);
                    int index = mappings.indexOf(plan.before);
                    if (index >= 0) {
                        mappings.set(index, plan.after);
                    }
                }
                source.refreshDomainTypes();
                position = at;
                source.acknowledge(at.lsn);
                if (transaction != null) {
                    metrics.recordBatch(transaction, applied);
                }
                for (int i = 0; i < plans.size(); i++) {
                    PostgresSchemaPlan plan = plans.get(i);
                    logger.info("[DBSYNCER][{}] followed the source schema of {} at {}: {}{}", job.name,
                            plan.after.source().qualifiedName(), at, plan.describe(),
                            plan.readColumns.isEmpty() ? "" : " (" + backfilled[i] + " rows backfilled)");
                }
                return true;
            } finally {
                flushLock.unlock();
            }
        } catch (SQLException e) {
            throw new SyncPauseException("cannot follow the source schema change at " + at + ": " + e.getMessage()
                    + ". The checkpoint was not advanced. Run resync for the job.");
        } finally {
            if (transaction != null && transaction.events() instanceof SpillableEventList spilled) {
                spilled.close();
            }
        }
    }

    private boolean targetExists(TableMapping mapping) throws SQLException {
        return target.call(() -> DuckDbDdlGenerator.tableExists(target.connection(), mapping.target().catalog,
                mapping.target().schema, mapping.target().table));
    }

    private boolean needsSnapshot(Map<String, SyncStateStore.TableState> states) {
        for (TableMapping mapping : mappings) {
            SyncStateStore.TableState tableState = states.get(mapping.sourceKey());
            if (tableState == null || !tableState.snapshotDone) {
                return true;
            }
        }
        return false;
    }

    private void saveCheckpoint(TxPosition checkpointPosition) throws SQLException {
        target.call(() -> {
            stateStore.saveCheckpoint(target.connection(), job.name, checkpointPosition, 0);
            return null;
        });
    }

    /**
     * 清理检查点与表状态：这两张表也由批次事务写，必须走目标单写连接
     * （DuckDB 不允许两个连接同时写同一张表）。
     */
    private void clearState() throws SQLException {
        target.call(() -> {
            Connection connection = target.connection();
            stateStore.clearCheckpoint(connection, job.name);
            stateStore.clearTableStates(connection, job.name);
            stateStore.clearSourceLayouts(connection, job.name);
            return null;
        });
    }

    /**
     * DDL 准入：独占 flush 锁（定时 flush 线程会在锁上等待），先提交 DDL 之前的行事件，
     * 再执行「DDL + 位点」的原子提交。这样 DDL 不会与批写入并发修改同一份 {@code TargetTable}。
     */
    private void applyDdl(DdlAction action) throws Exception {
        flushLock.lock();
        try {
            flushBuffer();
            action.run();
        } finally {
            flushLock.unlock();
        }
    }

    // ------------------------------------------------------------------ 状态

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
        if (abandoned) {
            return;
        }
        try {
            stateStore.upsertJob(job.name, configHash, state.name(), state.name(), job.source,
                    target.catalog(), targetConfig.schema);
        } catch (SQLException e) {
            logger.warn("[DBSYNCER][{}] cannot persist job state: {}", job.name, e.getMessage());
        }
    }

    private void persistState() {
        if (abandoned) {
            return;
        }
        try {
            stateStore.updateJobState(job.name, state.name(), state.name(), lastError);
        } catch (SQLException e) {
            logger.warn("[DBSYNCER][{}] cannot persist state: {}", job.name, e.getMessage());
        }
    }

    private void markStopped() {
        if (abandoned) {
            return;
        }
        try {
            stateStore.markStopped(job.name, state.name());
        } catch (SQLException e) {
            logger.warn("[DBSYNCER][{}] cannot mark stopped: {}", job.name, e.getMessage());
        }
    }

    private void recordFailedDdl(String ddl) {
        this.lastFailedDdl = ddl;
    }

    // ------------------------------------------------------------------ 状态快照

    public JSONObject status() {
        JSONObject json = new JSONObject();
        json.put("name", job.name);
        json.put("description", job.description);
        json.put("state", state.name());
        json.put("phase", state == JobState.STREAMING ? "CDC" : state.name());
        json.put("mode", job.mode.yaml);
        json.put("appendOnly", job.appendOnly);
        json.put("configHash", configHash);
        json.put("orphaned", orphaned);
        json.put("startedAt", startedAt <= 0 ? null : Instant.ofEpochMilli(startedAt).toString());
        json.put("stoppedAt", completedAt <= 0 ? null : Instant.ofEpochMilli(completedAt).toString());
        json.put("uptimeSeconds", uptimeSeconds());
        json.put("lastError", lastError);
        json.put("lastFailedDdl", lastFailedDdl);
        json.put("source", sourceStatus());
        json.put("target", targetStatus());
        putCheckpointAndLag(json);
        json.put("metrics", metricsStatus());
        json.put("tables", tableStatus());
        return json;
    }

    /** 运行中按当前时间算，已结束的运行按 stoppedAt 冻结（停止后不再增长）。 */
    private long uptimeSeconds() {
        if (startedAt <= 0) {
            return 0;
        }
        long end = completedAt > 0 ? completedAt : System.currentTimeMillis();
        return Math.max(0, (end - startedAt) / 1000);
    }

    private JSONObject sourceStatus() {
        JSONObject json = new JSONObject();
        json.put("name", job.source);
        SyncConfig.ConnectionConfig connection = config.connections.get(job.source);
        json.put("type", connection == null ? null : connection.type.name().toLowerCase(Locale.ROOT));
        return json;
    }

    private JSONObject targetStatus() {
        JSONObject json = new JSONObject();
        json.put("name", job.target);
        json.put("catalog", target.catalog());
        json.put("schema", targetConfig.schema);
        return json;
    }

    private void putCheckpointAndLag(JSONObject json) {
        TxPosition current = position;
        if (current == null) {
            return;
        }
        JSONObject checkpoint = new JSONObject();
        checkpoint.put("type", current.typeName());
        checkpoint.put("value", current.display());
        if (!current.isPg()) {
            checkpoint.put("gtidSet", current.gtidSet);
            checkpoint.put("serverUuid", current.serverUuid);
        }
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
        Long lagSeconds = state == JobState.STREAMING ? lagSeconds() : null;
        if (lag != null || lagSeconds != null) {
            JSONObject lagJson = new JSONObject();
            if (lag != null) {
                lagJson.put("bytes", lag);
            }
            if (lagSeconds != null) {
                lagJson.put("seconds", lagSeconds);
            }
            lagJson.put("updatedAt", Instant.now().toString());
            json.put("lag", lagJson);
        }
    }

    /**
     * 目标数据落后源库多少秒：最早一个尚未提交到目标的事务，在源库提交至今的时间。
     *
     * <ul>
     *   <li>有未提交的事件（缓冲中或正在写入）：按其中最早事务的源库提交时间；</li>
     *   <li>没有：目标已包含读到的全部事务。读取端已追平（收到心跳）记 0，否则按最近读到的事务计
     *       （读取端还在追历史 binlog）；</li>
     * </ul>
     * 源库提交时间：MySQL 来自 binlog（GTID 事件的 original commit timestamp，没有时用事件头时间），
     * PostgreSQL 来自 pgoutput 的 Begin 消息；与本机时钟相减，两边时钟不同步时会有偏差，负值记 0。
     * "已追平"：MySQL 看 binlog 心跳，PostgreSQL 看 walsender 的 keepalive（见 {@link PostgresSource#caughtUp()}）。
     */
    private Long lagSeconds() {
        long now = System.currentTimeMillis();
        long inFlight = inFlightSourceTime;
        long oldest = buffer.oldestSourceTime();
        MySqlSource mysql = mysqlSource;
        if (mysql != null) {
            return lagSeconds(now, inFlight, oldest, mysql.caughtUp(), mysql.lastReadSourceTime());
        }
        PostgresSource pg = source;
        if (pg != null) {
            // 有未写入的事件时不需要判断追平（还要访问源库）
            boolean caughtUp = earliest(inFlight, oldest) <= 0 && pg.caughtUp();
            return lagSeconds(now, inFlight, oldest, caughtUp, pg.lastReadSourceTime());
        }
        return null;
    }

    /** {@link #lagSeconds()} 的纯计算部分；时间均为 epoch 毫秒，0 表示没有。 */
    static Long lagSeconds(long now, long inFlight, long oldestBuffered, boolean caughtUp, long lastRead) {
        long pending = earliest(inFlight, oldestBuffered);
        long reference;
        if (pending > 0) {
            reference = pending;
        } else if (caughtUp) {
            return 0L;
        } else {
            reference = lastRead;
        }
        if (reference <= 0) {
            return null;
        }
        return Math.max(0, (now - reference) / 1000);
    }

    private static long earliest(long a, long b) {
        if (a <= 0) {
            return b;
        }
        if (b <= 0) {
            return a;
        }
        return Math.min(a, b);
    }

    private JSONObject metricsStatus() {
        JSONObject json = new JSONObject();
        json.put("eventsRead", metrics.eventsRead.get());
        json.put("eventsApplied", metrics.eventsApplied.get());
        MySqlSource currentMySql = mysqlSource;
        PostgresSource currentPg = source;
        if (currentMySql != null) {
            json.put("spilledTransactions", currentMySql.spilledTransactions());
        } else if (currentPg != null) {
            json.put("spilledTransactions", currentPg.spilledTransactions());
        }
        json.put("inserts", metrics.inserts.get());
        json.put("updates", metrics.updates.get());
        json.put("deletes", metrics.deletes.get());
        json.put("batches", metrics.batches.get());
        json.put("lastCommitAt", metrics.lastCommitAt <= 0 ? null
                : Instant.ofEpochMilli(metrics.lastCommitAt).toString());
        return json;
    }

    private JSONArray tableStatus() {
        JSONArray tables = new JSONArray();
        Map<String, SyncStateStore.TableState> states;
        try {
            states = stateStore.loadTableStates(job.name);
        } catch (SQLException e) {
            return tables;
        }
        for (TableMapping mapping : mappings) {
            JSONObject table = new JSONObject();
            table.put("source", mapping.source().qualifiedName());
            table.put("target", mapping.target().schema + "." + mapping.target().table);
            SyncStateStore.TableState tableState = states.get(mapping.sourceKey());
            table.put("snapshotDone", tableState != null && tableState.snapshotDone);
            table.put("snapshotRows", tableState == null ? 0 : tableState.snapshotRows);
            table.put("lastOp", tableState == null ? null : tableState.lastOp);
            tables.add(table);
        }
        return tables;
    }
}
