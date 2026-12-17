package org.slackerdb.dbsyncer.source.postgres;

import org.postgresql.PGConnection;
import org.postgresql.replication.LogSequenceNumber;
import org.postgresql.replication.PGReplicationStream;
import org.postgresql.replication.fluent.logical.ChainedLogicalStreamBuilder;
import org.slackerdb.dbsyncer.config.ConfigMerge;
import org.slackerdb.dbsyncer.config.SyncConfig;
import org.slackerdb.dbsyncer.model.ChangeBatch;
import org.slackerdb.dbsyncer.model.ChangeEvent;
import org.slackerdb.dbsyncer.model.SpillableEventList;
import org.slackerdb.dbsyncer.model.SyncPauseException;
import org.slackerdb.dbsyncer.model.TxPosition;
import org.slackerdb.dbsyncer.source.BatchConsumer;
import org.slackerdb.dbsyncer.source.FlushHandler;
import org.slackerdb.dbsyncer.source.SnapshotTableConsumer;
import org.slackerdb.dbsyncer.source.SourceConnections;
import org.slackerdb.dbsyncer.model.SourceTable;
import org.slackerdb.dbsyncer.source.TableMappingRef;
import org.slackerdb.dbsyncer.source.TableSnapshotReader;
import org.slackerdb.dbsyncer.model.TableMapping;
import org.slackerdb.dbsyncer.util.ReplicationNames;
import org.slackerdb.dbsyncer.util.SqlIdentifiers;
import org.slf4j.Logger;

import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * PostgreSQL 源：publication/slot 维护、快照、WAL（pgoutput）读取、LSN 反馈。
 */
public final class PostgresSource {

    private final SyncConfig.ConnectionConfig connectionConfig;
    private final SyncConfig.JobConfig job;
    private final SyncConfig.ReplicationConfig replication;
    private final SyncConfig.ReconnectConfig reconnect;
    private final FlushHandler beforeReconnect;
    private final List<TableMapping> mappings;
    private final Logger logger;
    /** 运行期发现源表结构变化后要暂停的原因；读线程在下一次读消息前抛出（结构比对可能在别的线程里做）。 */
    private volatile String pendingPause;
    private final java.util.concurrent.atomic.AtomicBoolean abortRequested =
            new java.util.concurrent.atomic.AtomicBoolean();

    private volatile boolean stopped;
    private volatile PGReplicationStream stream;
    private volatile Connection replicationConnection;
    private volatile int replicationBackendPid;
    private volatile long appliedLsn;
    /** {@code money} 的小数位数（{@code lc_monetary}），快照与增量解码共用。 */
    private volatile int moneyScale = 2;
    /** 最近读完的事务在源库的提交时间（epoch 毫秒）；0 表示还没读到。 */
    private volatile long lastReadSourceTime;
    /** 最近一条数据消息之后驱动记录的接收 LSN；之后它再前进，只能是 walsender 的 keepalive。 */
    private volatile long lastDataReceiveLsn;
    /** 一个事务的变更超过这个字节数后溢出到临时文件（{@code batch.maxBufferedBytes}），见 {@link SpillableEventList}。 */
    private final long transactionSpillBytes;
    private volatile long spilledTransactions;

    /** 正在读的事务的源库提交时间（来自 Begin）；只在读线程里用。 */
    private long pendingCommitTime;

    public PostgresSource(SyncConfig.ConnectionConfig connectionConfig, SyncConfig.JobConfig job,
                          List<TableMapping> mappings, SyncConfig.ReconnectConfig reconnect,
                          FlushHandler beforeReconnect, long transactionSpillBytes, Logger logger) {
        this.transactionSpillBytes = transactionSpillBytes;
        this.connectionConfig = connectionConfig;
        this.job = job;
        this.mappings = mappings;
        this.replication = ConfigMerge.replication(connectionConfig, job);
        this.reconnect = reconnect;
        this.beforeReconnect = beforeReconnect;
        this.logger = logger;
    }

    /** 当前 WAL 与已应用 LSN 的字节差；用于 /dbsyncer/jobs 状态。 */
    public Long lagBytes(long appliedLsn) {
        if (appliedLsn <= 0) {
            return null;
        }
        try (Connection connection = openProbeJdbc();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT pg_wal_lsn_diff(pg_current_wal_lsn(), ?::pg_lsn)")) {
            statement.setString(1, LogSequenceNumber.valueOf(appliedLsn).asString());
            try (ResultSet rs = statement.executeQuery()) {
                if (rs.next()) {
                    long lag = (long) rs.getDouble(1);
                    return Math.max(0, lag);
                }
            }
        } catch (SQLException e) {
            logger.debug("[DBSYNCER][{}] lag query failed: {}", job.name, e.getMessage());
        }
        return null;
    }

    /** 周期比对源表结构的间隔（毫秒），0 关闭；见 {@link #checkSourceSchema()}。 */
    public long schemaCheckIntervalMs() {
        return replication.schemaCheckIntervalMs;
    }

    /** 溢出到磁盘的事务数（{@code metrics.spilledTransactions}）。 */
    public long spilledTransactions() {
        return spilledTransactions;
    }

    /** 最近读完的事务在源库的提交时间（epoch 毫秒）；0 表示还没读到。 */
    public long lastReadSourceTime() {
        return lastReadSourceTime;
    }

    /**
     * 读取端是否已追平源库（lag 秒数在没有未写入事件时据此记 0）。
     *
     * <p>walsender 解码完全部 WAL、开始等新 WAL 时，若客户端确认的位置落后于它已发送的位置，会发一个
     * keepalive（PG {@code WalSndWaitForWal}）。驱动在 {@code read()} 里消化 keepalive，只把接收 LSN
     * 推到它带的位置；所以"最后一条数据消息之后接收 LSN 又前进了"就说明 walsender 等过新 WAL。
     * 源库完全没有新 WAL 时 keepalive 不会推进 LSN（比如刚重连），这时查一次本作业 walsender 的
     * {@code sent_lsn} 是否已到 {@code pg_current_wal_flush_lsn()}。</p>
     */
    public boolean caughtUp() {
        PGReplicationStream current = stream;
        if (current == null) {
            return false;
        }
        if (current.getLastReceiveLSN().asLong() > lastDataReceiveLsn) {
            return true;
        }
        int pid = replicationBackendPid;
        if (pid <= 0) {
            return false;
        }
        try (Connection connection = openProbeJdbc();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT sent_lsn >= pg_current_wal_flush_lsn() FROM pg_stat_replication WHERE pid = ?")) {
            statement.setInt(1, pid);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        } catch (SQLException e) {
            logger.debug("[DBSYNCER][{}] caught-up probe failed: {}", job.name, e.getMessage());
            return false;
        }
    }

    /** 删除作业时清理自动派生的 slot/publication；显式配置的名称不自动删除。 */
    public static void cleanupReplication(SyncConfig.JobConfig job, SyncConfig.ConnectionConfig connection,
                                          Logger logger) {
        if (connection == null || connection.type != SyncConfig.SourceType.POSTGRES
                || job.replication.namesSpecified() || connection.replication.namesSpecified()) {
            return;
        }
        String publication = ReplicationNames.publication(job.name);
        String slot = ReplicationNames.slot(job.name);
        try (Connection jdbc = SourceConnections.open(connection)) {
            try (PreparedStatement statement = jdbc.prepareStatement(
                    "SELECT pg_drop_replication_slot(slot_name) FROM pg_replication_slots WHERE slot_name=?")) {
                statement.setString(1, slot);
                statement.execute();
            }
            try (Statement statement = jdbc.createStatement()) {
                statement.execute("DROP PUBLICATION IF EXISTS " + SqlIdentifiers.quote(publication));
            }
            logger.info("[DBSYNCER][{}] dropped PostgreSQL publication [{}] and slot [{}]",
                    job.name, publication, slot);
        } catch (Exception e) {
            logger.warn("[DBSYNCER][{}] cannot clean PostgreSQL replication objects: {}",
                    job.name, e.getMessage());
        }
    }

    /**
     * 启动 CDC 前的准备工作：校验 wal_level、维护 publication、无主键表设 REPLICA IDENTITY FULL、
     * 确认复制槽。返回本次 CDC 的起点。
     */
    public Prepared prepare(long resumeLsn) throws SQLException {
        String publication = replication.publication == null || replication.publication.isBlank()
                ? ReplicationNames.publication(job.name)
                : replication.publication;
        String slot = replication.slot == null || replication.slot.isBlank()
                ? ReplicationNames.slot(job.name)
                : replication.slot;
        // startWal() 从这里读回最终名称。
        replication.publication = publication;
        replication.slot = slot;

        try (Connection connection = openJdbc()) {
            checkWalLevel(connection);
            moneyScale = queryMoneyScale(connection);
            ensurePublication(connection, publication);
            applyReplicaIdentityFull(connection);
        }

        long slotLsn = ensureSlot(slot, resumeLsn);
        long startLsn = resumeLsn > 0 ? resumeLsn : slotLsn;
        appliedLsn = startLsn;
        return new Prepared(startLsn);
    }

    private static int queryMoneyScale(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(PgValues.moneyScaleQuery())) {
            return rs.next() ? rs.getInt(1) : 2;
        }
    }

    /** 域类型 OID → 基础类型 OID（来自建映射时读的 {@code pg_attribute}/{@code pg_type}）。 */
    private Map<Integer, Integer> domainBaseTypes() {
        Map<Integer, Integer> result = new java.util.HashMap<>();
        for (TableMapping mapping : mappings) {
            for (SourceTable.SourceColumn column : mapping.source().columns) {
                if (column.pgBaseTypeOid != 0 && column.pgBaseTypeOid != column.pgTypeOid) {
                    result.put(column.pgTypeOid, column.pgBaseTypeOid);
                }
            }
        }
        return result;
    }

    private void checkWalLevel(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SHOW wal_level")) {
            if (!rs.next() || !"logical".equalsIgnoreCase(rs.getString(1))) {
                throw new SQLException("wal_level must be logical. Set wal_level=logical and restart PostgreSQL.");
            }
        }
    }

    private void ensurePublication(Connection connection, String publication) throws SQLException {
        List<String> tables = new ArrayList<>();
        for (TableMapping mapping : mappings) {
            tables.add(SqlIdentifiers.quote(mapping.source().schema) + "."
                    + SqlIdentifiers.quote(mapping.source().table));
        }
        if (tables.isEmpty()) {
            throw new SQLException("no target tables for publication");
        }
        String tableList = String.join(", ", tables);
        if (publicationExists(connection, publication)) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER PUBLICATION " + SqlIdentifiers.quote(publication)
                        + " SET TABLE " + tableList);
            }
            logger.info("[DBSYNCER][{}] publication [{}] updated: {}", job.name, publication, tables);
        } else {
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE PUBLICATION " + SqlIdentifiers.quote(publication)
                        + " FOR TABLE " + tableList);
            }
            logger.info("[DBSYNCER][{}] publication [{}] created: {}", job.name, publication, tables);
        }
    }

    private boolean publicationExists(Connection connection, String publication) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM pg_publication WHERE pubname=?")) {
            statement.setString(1, publication);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * 无主键表没有稳定行标识，PG 不会为 UPDATE/DELETE 提供 before image；设为 FULL 让逻辑复制
     * 至少能下发旧行。作业级 {@code primaryKey} 覆盖不影响这里：它不是 PG 的行标识。
     */
    private void applyReplicaIdentityFull(Connection connection) throws SQLException {
        for (TableMapping mapping : mappings) {
            if (!mapping.source().primaryKey.isEmpty()) {
                continue;
            }
            String table = SqlIdentifiers.quote(mapping.source().schema) + "."
                    + SqlIdentifiers.quote(mapping.source().table);
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE " + table + " REPLICA IDENTITY FULL");
            }
            logger.info("[DBSYNCER][{}] set REPLICA IDENTITY FULL on {}",
                    job.name, mapping.source().qualifiedName());
        }
    }

    private long ensureSlot(String slot, long resumeLsn) throws SQLException {
        try (Connection connection = openJdbc()) {
            Long existing = existingSlotLsn(connection, slot);
            if (existing != null) {
                if (resumeLsn > 0 && existing > resumeLsn) {
                    throw new SQLException("replication slot [" + slot + "] is at "
                            + LogSequenceNumber.valueOf(existing).asString()
                            + ", ahead of checkpoint LSN "
                            + LogSequenceNumber.valueOf(resumeLsn).asString()
                            + "; refusing to skip WAL. Run resync.");
                }
                logger.info("[DBSYNCER][{}] reusing replication slot [{}] at {}", job.name, slot,
                        LogSequenceNumber.valueOf(existing).asString());
                return existing;
            }
            if (resumeLsn > 0) {
                throw new SQLException("replication slot [" + slot + "] is missing but checkpoint LSN "
                        + LogSequenceNumber.valueOf(resumeLsn).asString()
                        + " exists; PostgreSQL cannot recreate a logical slot at a historical LSN. "
                        + "Run resync explicitly to rebuild the target and restart CDC.");
            }
            try (Connection replicationConn = openReplication()) {
                PGConnection pg = replicationConn.unwrap(PGConnection.class);
                LogSequenceNumber consistent = pg.getReplicationAPI()
                        .createReplicationSlot()
                        .logical()
                        .withSlotName(slot)
                        .withOutputPlugin("pgoutput")
                        .make()
                        .getConsistentPoint();
                logger.info("[DBSYNCER][{}] replication slot [{}] created at {}", job.name, slot,
                        consistent.asString());
                return consistent.asLong();
            }
        }
    }

    private Long existingSlotLsn(Connection connection, String slot) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT confirmed_flush_lsn, restart_lsn FROM pg_replication_slots WHERE slot_name=?")) {
            statement.setString(1, slot);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                String lsn = rs.getString(1);
                if (lsn == null) {
                    lsn = rs.getString(2);
                }
                return lsn == null ? null : LogSequenceNumber.valueOf(lsn).asLong();
            }
        }
    }

    /** 阻塞读取 WAL，按事务回调；连接中断按配置重连。 */
    public void startWal(long startLsn, BatchConsumer consumer) throws Exception {
        long lsn = startLsn;
        int failures = 0;
        while (!stopped && !Thread.currentThread().isInterrupted()) {
            long connectedAt = 0;
            try {
                try (Connection replicationConn = openReplication()) {
                    replicationConnection = replicationConn;
                    PGConnection pg = replicationConn.unwrap(PGConnection.class);
                    replicationBackendPid = pg.getBackendPID();
                    ChainedLogicalStreamBuilder builder = pg.getReplicationAPI()
                            .replicationStream()
                            .logical()
                            .withSlotName(replication.slot)
                            .withSlotOption("proto_version", 1)
                            .withSlotOption("publication_names", replication.publication)
                            .withStartPosition(LogSequenceNumber.valueOf(lsn))
                            .withStatusInterval(statusIntervalMillis(), TimeUnit.MILLISECONDS);
                    stream = builder.start();
                    lastDataReceiveLsn = stream.getLastReceiveLSN().asLong();
                    connectedAt = System.currentTimeMillis();
                    logger.info("[DBSYNCER][{}] logical replication started at {} (slot={}, publication={})",
                            job.name, LogSequenceNumber.valueOf(lsn).asString(), replication.slot,
                            replication.publication);
                    readLoop(consumer);
                }
            } catch (Exception e) {
                String pause = pendingPause;
                if (pause != null) {
                    // checkSourceSchema 为了唤醒阻塞的 read() 终止了复制连接
                    throw new SyncPauseException(pause);
                }
                if (stopped) {
                    return;
                }
                if (e instanceof SyncPauseException) {
                    throw e;
                }
                if (!isConnectionFailure(e)) {
                    throw e;
                }
                long stable = connectedAt == 0 ? 0 : System.currentTimeMillis() - connectedAt;
                if (stable >= 10_000) {
                    failures = 0;
                }
                failures++;
                if (failures > reconnect.maxAttempts) {
                    throw new SQLException("PostgreSQL replication failed after " + failures + " attempts", e);
                }
                logger.warn("[DBSYNCER][{}] replication disconnected ({}), reconnect {}/{} in {} ms",
                        job.name, e.getMessage(), failures, reconnect.maxAttempts, reconnect.intervalMs);
                if (!sleep(reconnect.intervalMs)) {
                    return;
                }
                beforeReconnect.flush();
                lsn = appliedLsn > 0 ? appliedLsn : lsn;
            } finally {
                closeStream();
            }
        }
    }

    private int statusIntervalMillis() {
        long value = Math.max(100, replication.statusIntervalMs);
        return (int) Math.min(Integer.MAX_VALUE, value);
    }

    private void readLoop(BatchConsumer consumer) throws Exception {
        PgOutputDecoder decoder = new PgOutputDecoder(domainBaseTypes(), moneyScale);
        // 当前事务的变更；大事务溢出到磁盘。读到一半断线时，这个事务会在重连后从头重发，临时文件在 finally 里删除。
        SpillableEventList[] events = {new SpillableEventList(transactionSpillBytes)};
        try {
            readMessages(decoder, events, consumer);
        } finally {
            events[0].close();
        }
    }

    private void readMessages(PgOutputDecoder decoder, SpillableEventList[] transaction, BatchConsumer consumer)
            throws Exception {
        while (!stopped && !Thread.currentThread().isInterrupted()) {
            String pause = pendingPause;
            if (pause != null) {
                // 停在事务之间或事务中间都可以：读到一半的事务丢弃，检查点仍是上一个已写入的事务。
                throw new SyncPauseException(pause);
            }
            SpillableEventList events = transaction[0];
            PGReplicationStream current = stream;
            if (current == null) {
                return;
            }
            // 阻塞读：有数据消息才返回（驱动在里面处理 keepalive、按 statusInterval 发反馈）；
            // 要从别的线程叫醒它只能终止复制连接，见 abortReplication。
            ByteBuffer buffer = current.read();
            if (buffer == null) {
                continue;
            }
            lastDataReceiveLsn = current.getLastReceiveLSN().asLong();
            char messageType = (char) (buffer.get() & 0xFF);
            long[] commitEndLsn = {0};
            PgOutputDecoder.Callback callback = new PgOutputDecoder.Callback() {
                @Override
                public void onInsert(PgOutputDecoder.RelationInfo relation, Map<String, Object> after) {
                    events.add(ChangeEvent.insert(relation.schema, relation.table, after, pendingCommitTime));
                }

                @Override
                public void onUpdate(PgOutputDecoder.RelationInfo relation, Map<String, Object> before,
                                     Map<String, Object> after, Set<String> missing) {
                    if (requireBeforeImage(relation, "UPDATE")) {
                        return;
                    }
                    events.add(ChangeEvent.update(relation.schema, relation.table, before, after, missing,
                            pendingCommitTime));
                }

                @Override
                public void onDelete(PgOutputDecoder.RelationInfo relation, Map<String, Object> before) {
                    if (requireBeforeImage(relation, "DELETE")) {
                        return;
                    }
                    events.add(ChangeEvent.delete(relation.schema, relation.table, before, pendingCommitTime));
                }

                @Override
                public void onRelation(PgOutputDecoder.RelationInfo relation) {
                    validateRelation(relation);
                }

                @Override
                public void onTruncate(List<PgOutputDecoder.RelationInfo> relations, boolean cascade) {
                    for (PgOutputDecoder.RelationInfo relation : relations) {
                        events.add(ChangeEvent.truncate(relation.schema, relation.table, pendingCommitTime));
                    }
                }

                @Override
                public void onBegin(long finalLsn, long commitTimeMillis) {
                    // 事务最终 LSN；检查点用 Commit 的 end LSN（与它一致）。
                    // 提交时间在 Begin 里就有：事件时间（表状态的 last_event_at）与 lag 秒数都用它。
                    pendingCommitTime = commitTimeMillis;
                }

                @Override
                public void onCommit(long endLsn) {
                    commitEndLsn[0] = endLsn;
                }
            };
            decoder.decode(messageType, buffer, callback);
            if (commitEndLsn[0] != 0) {
                long sourceTime = pendingCommitTime;
                if (sourceTime > 0) {
                    lastReadSourceTime = sourceTime;
                }
                // 整个事务交出去，不复制：大事务已经溢出到磁盘，复制会把它读回内存。
                transaction[0] = new SpillableEventList(transactionSpillBytes);
                if (events.spilled()) {
                    spilledTransactions++;
                    logger.info("[DBSYNCER][{}] large transaction ({} change events) was spilled to disk",
                            job.name, events.size());
                }
                ChangeBatch batch = new ChangeBatch(events, TxPosition.pg(commitEndLsn[0]), sourceTime);
                consumer.accept(batch);
            }
        }
    }

    /** 目标批提交/检查点完成后由 JobRuntime 调用，避免提前 ACK 未落盘事务。 */
    public void acknowledge(long lsn) {
        if (lsn > appliedLsn) {
            appliedLsn = lsn;
            feedback(lsn);
        }
    }

    private synchronized void feedback(long lsn) {
        PGReplicationStream current = stream;
        if (current == null || lsn <= 0) {
            return;
        }
        try {
            LogSequenceNumber number = LogSequenceNumber.valueOf(lsn);
            current.setAppliedLSN(number);
            current.setFlushedLSN(number);
            current.forceUpdateStatus();
        } catch (Exception e) {
            logger.debug("[DBSYNCER][{}] feedback failed: {}", job.name, e.getMessage());
        }
    }

    /**
     * 目标表没有主键时无法定位行，UPDATE/DELETE 只能跳过；作业级 {@code primaryKey} 覆盖
     * 同样会写进目标主键，所以这里看目标主键而不是源库主键。
     */
    /**
     * 目标表没有主键时，UPDATE/DELETE 靠前镜像（整行旧值）定位一行（{@code DuckDbWriter.locateOneRow}），
     * 所以源表必须是 {@code REPLICA IDENTITY FULL}（{@code prepare} 会设置）。运行期被改掉时，WAL 里的这些变更
     * 已经没有完整旧行，跳过会让目标悄悄与源库不一致：暂停作业。始终返回 false（不跳过）。
     */
    private boolean requireBeforeImage(PgOutputDecoder.RelationInfo relation, String operation) {
        String key = (relation.schema + "." + relation.table).toLowerCase(Locale.ROOT);
        TableMapping mapping = mappingFor(key);
        if (mapping == null || mapping.hasPrimaryKey() || relation.replicaIdentity == 'f') {
            return false;
        }
        throw new SyncPauseException("source table " + mapping.source().qualifiedName()
                + " has no primary key and its REPLICA IDENTITY is '" + relation.replicaIdentity
                + "', not FULL: its " + operation + " events carry no full before image, so the target row"
                + " cannot be located. Run ALTER TABLE ... REPLICA IDENTITY FULL (or add a primary key)"
                + " and resync the job.");
    }

    private TableMapping mappingFor(String key) {
        for (TableMapping candidate : mappings) {
            if (candidate.sourceKey().equals(key)) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 收到 Relation 消息（每个连接上每张表第一次 DML 之前，以及这张表结构变化后的下一次 DML 之前）。
     *
     * <p>与已知结构（检查点时刻保存的）不同就暂停，不放弃这张表：放弃会让检查点越过这张表之后的变更，
     * 那些变更和 DDL 改掉的已有行（{@code ADD COLUMN ... DEFAULT} 等不产生行事件）都找不回来。
     * 消息一致时再比一次源库目录：删一列再加回同名同类型的列，消息看不出来，只有列号变了。</p>
     */
    private void validateRelation(PgOutputDecoder.RelationInfo relation) {
        TableMapping mapping = mappingFor(relation);
        if (mapping == null) {
            return;
        }
        List<String> differences = PgSchemaCheck.relationDifferences(mapping.source(), relation);
        if (differences.isEmpty()) {
            try (Connection connection = openProbeJdbc()) {
                differences = PgSchemaCheck.catalogDifferences(connection, mapping.source());
            } catch (SQLException e) {
                // 下一次周期比对（schemaCheckIntervalMs）会再查
                logger.warn("[DBSYNCER][{}] cannot check the catalog of {}: {}", job.name,
                        mapping.source().qualifiedName(), e.getMessage());
                return;
            }
        }
        if (!differences.isEmpty()) {
            throw new SyncPauseException(PgSchemaCheck.pauseMessage(mapping.source().qualifiedName(),
                    differences, "in the WAL stream"));
        }
    }

    /** 按表 OID 找映射（改表名后 Relation 里是新名字、OID 不变），找不到再按表名。 */
    private TableMapping mappingFor(PgOutputDecoder.RelationInfo relation) {
        long relid = relation.relationId & 0xFFFFFFFFL;
        for (TableMapping candidate : mappings) {
            if (candidate.source().pgRelid == relid) {
                return candidate;
            }
        }
        return mappingFor((relation.schema + "." + relation.table).toLowerCase(Locale.ROOT));
    }

    /**
     * 比对所有表的源库目录与已知结构（JobRuntime 按 {@code replication.schemaCheckIntervalMs} 周期调用）。
     * 改了结构却一直没有 DML 的表，流里不会有 Relation 消息，只能这样发现；发现后读线程在下一次读消息前暂停。
     */
    public void checkSourceSchema() {
        if (pendingPause != null || stopped) {
            return;
        }
        try (Connection connection = openProbeJdbc()) {
            for (TableMapping mapping : mappings) {
                List<String> differences = PgSchemaCheck.catalogDifferences(connection, mapping.source());
                if (!differences.isEmpty()) {
                    pendingPause = PgSchemaCheck.pauseMessage(mapping.source().qualifiedName(), differences,
                            "on the source");
                    logger.warn("[DBSYNCER][{}] {}", job.name, pendingPause);
                    // read() 在没有新消息时一直阻塞（keepalive 在驱动里消化掉），终止复制连接让读线程醒来暂停。
                    abortReplication();
                    return;
                }
            }
        } catch (SQLException e) {
            logger.debug("[DBSYNCER][{}] schema check failed: {}", job.name, e.getMessage());
        }
    }

    /**
     * 启动续传前比对检查点时刻保存的结构与源库当前目录，返回每张变了的表的暂停原因；空表示都一致。
     * 停机期间（或上次暂停时）的 DDL 在这里发现：从检查点重放的 WAL 里，没有 DML 的表不会再有 Relation 消息。
     */
    public static List<String> checkpointSchemaDifferences(Connection connection,
                                                           java.util.Collection<SourceTable> layouts)
            throws SQLException {
        List<String> result = new ArrayList<>();
        for (SourceTable layout : layouts) {
            List<String> differences = PgSchemaCheck.catalogDifferences(connection, layout);
            if (!differences.isEmpty()) {
                result.add(layout.qualifiedName() + ": " + String.join("; ", differences));
            }
        }
        return result;
    }

    /**
     * 全量快照，返回增量应从哪个 LSN 开始。
     *
     * <p>快照与复制起点必须严格对齐：建一个导出快照的临时 slot，在它导出的快照里读表
     * （{@code SET TRANSACTION SNAPSHOT}），增量从它的 consistent point 开始。PostgreSQL 保证导出的快照恰好包含
     * consistent point 之前提交的事务；walsender 按同一个 LSN 比较跳过起点之前提交的事务，
     * 所以作业自己的 slot 从这个点开始流，既不缺也不重。</p>
     *
     * <p>不能用 {@code pg_current_wal_lsn()} 加普通 REPEATABLE READ 快照：提交记录已写进 WAL、
     * 但还没对新快照可见的事务会两头落空（快照看不到，增量又从它之后开始）。
     * 也不重建作业自己的 slot：先删后建，崩在中间就丢了 slot。</p>
     *
     * <p>临时 slot 随复制连接关闭而删除；建它时要等当时正在运行的事务结束（长事务会让快照迟迟开始）。</p>
     */
    public long snapshotAll(SyncConfig.SnapshotConfig snapshot, SnapshotTableConsumer consumer)
            throws Exception {
        // 临时 slot 名：作业 slot 名截到 58 位加 _snap（PG 标识符最长 63）
        String base = replication.slot.length() > 58 ? replication.slot.substring(0, 58) : replication.slot;
        String tempSlot = base + "_snap";
        try (Connection replicationConn = openReplication(); Connection connection = openJdbc()) {
            PGConnection pg = replicationConn.unwrap(PGConnection.class);
            logger.info("[DBSYNCER][{}] creating temporary slot [{}] for the snapshot"
                    + " (waits for transactions running now to finish)", job.name, tempSlot);
            org.postgresql.replication.ReplicationSlotInfo slotInfo = pg.getReplicationAPI()
                    .createReplicationSlot()
                    .logical()
                    .withSlotName(tempSlot)
                    .withOutputPlugin("pgoutput")
                    .withTemporaryOption()
                    .make();
            String snapshotName = slotInfo.getSnapshotName();
            if (snapshotName == null || snapshotName.isBlank()) {
                throw new SQLException("temporary slot [" + tempSlot + "] exported no snapshot");
            }
            long snapshotLsn = slotInfo.getConsistentPoint().asLong();
            connection.setAutoCommit(false);
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            try {
                try (Statement statement = connection.createStatement()) {
                    // 必须是事务里的第一条语句；导出快照只在建 slot 的复制连接不再执行命令时有效
                    statement.execute("SET TRANSACTION SNAPSHOT '" + snapshotName.replace("'", "''") + "'");
                }
                logger.info("[DBSYNCER][{}] snapshot {} at {}", job.name, snapshotName,
                        slotInfo.getConsistentPoint().asString());
                for (TableMapping mapping : mappings) {
                    TableMappingRef table = ref(mapping);
                    consumer.begin(table);
                    long total = TableSnapshotReader.read(connection, table, snapshotSql(mapping),
                            snapshot.fetchSize, true, snapshotValues(mapping), consumer::rows);
                    consumer.end(table, total);
                    logger.info("[DBSYNCER][{}] snapshot table {} completed, rows={}", job.name,
                            mapping.source().qualifiedName(), total);
                }
                connection.rollback();
                return snapshotLsn;
            } catch (Exception e) {
                try {
                    connection.rollback();
                } catch (SQLException ignored) {
                }
                throw e;
            }
        }
    }

    /**
     * 快照按列取 PG 的文本输出（{@code getString}，即类型输出函数的结果），与 pgoutput 的文本走同一个转换器
     * （{@link PgValues}），快照值与增量值才一致。不用 JDBC 的类型化读取：{@code money} 会按 double 解析失败、
     * {@code infinity} 溢出、{@code timetz}/{@code interval}/{@code xml}/{@code point} 变成对象或别的格式。
     * 也不能在 SQL 里 {@code ::text}：那是类型转换，不是输出函数（{@code char(n)} 会去掉尾部空格，
     * {@code inet} 会带上掩码 {@code /32}）。
     */
    private static String snapshotSql(TableMapping mapping) {
        return "SELECT * FROM " + SqlIdentifiers.quote(mapping.source().schema)
                + "." + SqlIdentifiers.quote(mapping.source().table);
    }

    private TableSnapshotReader.ValueMapper snapshotValues(TableMapping mapping) {
        int scale = moneyScale;
        return (label, value) -> {
            SourceTable.SourceColumn column = mapping.source().column(label);
            int oid = column == null ? 0 : column.pgBaseTypeOid != 0 ? column.pgBaseTypeOid : column.pgTypeOid;
            return PgValues.convert(oid, (String) value, scale);
        };
    }

    private static TableMappingRef ref(TableMapping mapping) {
        return new TableMappingRef(mapping.source().schema, mapping.source().table);
    }

    public void stop() {
        stopped = true;
        abortReplication();
    }

    /**
     * 从其它线程中止阻塞中的 WAL 读。
     *
     * <p>pgjdbc 的 {@code read()} 会一直阻塞到服务端发来消息（最坏要等 walsender 的心跳，
     * 实测可达 60s+），而且 {@code stream.close()}/{@code connection.close()} 会和读线程抢同一把锁、
     * 同样卡住。所以这里异步关闭，并主动终止本次复制的后端进程（同角色允许），
     * 让读循环立即出错退出，stop 不会被拖住。</p>
     */
    private void abortReplication() {
        int pid = replicationBackendPid;
        if (stream == null && pid <= 0) {
            return;
        }
        if (!abortRequested.compareAndSet(false, true)) {
            return;
        }
        Thread closer = new Thread(() -> {
            terminateBackend(pid);
            closeStream();
        }, "dbsync-pg-abort-" + job.name);
        closer.setDaemon(true);
        closer.start();
    }

    private void terminateBackend(int pid) {
        if (pid <= 0) {
            return;
        }
        try (Connection admin = openProbeJdbc();
             PreparedStatement statement = admin.prepareStatement("SELECT pg_terminate_backend(?)")) {
            statement.setInt(1, pid);
            statement.execute();
            logger.info("[DBSYNCER][{}] terminated replication backend {} to stop", job.name, pid);
        } catch (SQLException e) {
            logger.debug("[DBSYNCER][{}] cannot terminate replication backend {}: {}",
                    job.name, pid, e.getMessage());
        }
    }

    private void closeStream() {
        PGReplicationStream current = stream;
        stream = null;
        if (current != null) {
            try {
                current.close();
            } catch (Exception ignored) {
            }
        }
        Connection connection = replicationConnection;
        replicationConnection = null;
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException ignored) {
            }
        }
    }

    private Connection openJdbc() throws SQLException {
        return SourceConnections.open(connectionConfig,
                Map.of("ApplicationName", "slackerdb-dbsyncer/" + job.name));
    }

    /**
     * 状态接口/停止用的短超时连接：源库半死时不能让 HTTP 线程或 abort 线程挂住。
     * PG 驱动的 {@code connectTimeout}/{@code socketTimeout} 单位都是秒。
     */
    private Connection openProbeJdbc() throws SQLException {
        return SourceConnections.open(connectionConfig, Map.of(
                "ApplicationName", "slackerdb-dbsyncer/" + job.name,
                "connectTimeout", "3",
                "socketTimeout", "5"));
    }

    private Connection openReplication() throws SQLException {
        return SourceConnections.open(connectionConfig, Map.of(
                "replication", "database",
                "assumeMinServerVersion", "9.4",
                "preferQueryMode", "simple",
                "ApplicationName", "slackerdb-dbsyncer/" + job.name));
    }

    private boolean sleep(long millis) {
        long remaining = millis;
        while (remaining > 0 && !stopped) {
            long chunk = Math.min(remaining, 200);
            try {
                Thread.sleep(chunk);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            remaining -= chunk;
        }
        return !stopped;
    }

    private static boolean isConnectionFailure(Throwable error) {
        Throwable current = error;
        while (current != null) {
            String message = current.getMessage();
            if (message != null) {
                String lower = message.toLowerCase(Locale.ROOT);
                if (lower.contains("connection") || lower.contains("broken pipe")
                        || lower.contains("socket") || lower.contains("terminating")
                        || lower.contains("i/o error") || lower.contains("connection reset")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    /** 本次 CDC 的起点（复制槽一致点或已有检查点）。 */
    public record Prepared(long startLsn) {
    }
}
