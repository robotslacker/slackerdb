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
import java.util.LinkedHashMap;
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
    /** 域类型 OID → 基础类型 OID；解码器持有同一个 map，跟随结构变化后补上新列的域类型。 */
    private final Map<Integer, Integer> domainBaseTypes = new java.util.concurrent.ConcurrentHashMap<>();
    /** 当前事务里 Relation 消息带来的结构变化（表键 → 变化），在提交时跟随；只在读线程里用。 */
    private final Map<String, SchemaChange> transactionChanges = new java.util.LinkedHashMap<>();
    /** 周期比对发现、等流读到标记消息再跟随的变化；{@link #markerNonce} 是那条标记。 */
    private final Object markerLock = new Object();
    private Map<String, SchemaChange> markerChanges = Map.of();
    private String markerSignature;
    private String markerNonce;
    private SchemaFollower follower;

    /** 标记消息的前缀（{@code pg_logical_emit_message}）；内容是 {@code 作业名:随机串}。 */
    static final String MARKER_PREFIX = "slackerdb.dbsyncer.schema";

    /**
     * 跟随源表结构变化（JobRuntime 实现）：先写完之前的事务，再在一个目标事务里改目标表、写入 {@code transaction}、
     * 回填、保存新结构和检查点 {@code position}。
     */
    public interface SchemaFollower {
        /**
         * @param transaction 带结构变化的事务（Relation 路径）；标记路径为 null
         * @return false 表示源库目录在发现之后又变了，要重新比对
         */
        boolean follow(ChangeBatch transaction, List<SchemaChange> changes, TxPosition position) throws Exception;
    }

    /**
     * 一张表的结构变化。
     *
     * @param stream   流在这个位置的结构（Relation 消息；列号未知）；null 表示按源库目录（标记路径）
     * @param changed  要回填的源列（新增、类型变了、删了再加回的列）
     * @param expected 发现时源库目录的结构（标记路径）；跟随前再读一次目录，不同就说明之后又改了
     * @param rowsBeforeXid 判断"新列要不要回填"时只看哪些行：大于 0 时是比这个事务号老的行（DDL 之后第一个写这张表的
     *                      事务，它和之后的事务改过的行都有行事件）；{@link #ALL_ROWS} 看全部行；0 表示不能省掉回填
     *                      （DDL 和之前的行事件在同一个事务里，那些行事件没有新列）
     */
    /**
     * @param truncateXid 流里在这个事务（xid）TRUNCATE 了这张分区表：分区都换了 relfilenode，这是流里有的、
     *                    已经应用的变化，跟随时不当成"单独 TRUNCATE 了分区"。0 表示没有。
     */
    public record SchemaChange(String tableKey, SourceTable stream, Set<String> changed, SourceTable expected,
                               long rowsBeforeXid, long truncateXid) {
    }

    /** {@link SchemaChange#rowsBeforeXid}：按源库全部行判断。 */
    public static final long ALL_ROWS = -1;
    private final java.util.concurrent.atomic.AtomicBoolean abortRequested =
            new java.util.concurrent.atomic.AtomicBoolean();

    private volatile boolean stopped;
    private volatile PGReplicationStream stream;
    private volatile Connection replicationConnection;
    private volatile int replicationBackendPid;
    private volatile boolean sentLsnHidden;
    private volatile long closedFlushedLsn;
    /** 读线程最后一次发出去的确认位置；每次连上时清零。 */
    private long sentFeedbackLsn;
    /** 空闲时两次非阻塞读之间睡多久。 */
    private static final long IDLE_POLL_MS = 10;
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
    /** 正在读的事务的事务号（来自 Begin），以及它已经写过的表；只在读线程里用。 */
    private long pendingXid;
    private final Set<String> transactionTables = new java.util.HashSet<>();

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
                     "SELECT (SELECT sent_lsn FROM pg_stat_replication WHERE pid = ?), pg_current_wal_flush_lsn()")) {
            statement.setInt(1, pid);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return false;
                }
                long flushed = LogSequenceNumber.valueOf(rs.getString(2)).asLong();
                String sent = rs.getString(1);
                if (sent != null) {
                    return LogSequenceNumber.valueOf(sent).asLong() >= flushed;
                }
                // 没有 pg_read_all_stats 时看不到 sent_lsn（自己的 walsender 也看不到）：退而比较接收位置，
                // 只在源库确实没有新 WAL 时成立，其余靠 keepalive
                if (!sentLsnHidden) {
                    sentLsnHidden = true;
                    logger.warn("[DBSYNCER][{}] cannot read sent_lsn from pg_stat_replication; lag.seconds"
                            + " may take up to the walsender keepalive interval to reach 0 on an idle source."
                            + " GRANT pg_read_all_stats TO the sync user to fix it.", job.name);
                }
                return current.getLastReceiveLSN().asLong() >= flushed;
            }
        } catch (SQLException e) {
            logger.debug("[DBSYNCER][{}] caught-up probe failed: {}", job.name, e.getMessage());
            return false;
        }
    }

    /**
     * 删除作业时清理自动派生的 slot/publication；显式配置的名称不自动删除（只配了 publication 时，
     * 派生的槽照样删：留着会一直占住 WAL）。
     */
    public static void cleanupReplication(SyncConfig.JobConfig job, SyncConfig.ConnectionConfig connection,
                                          Logger logger) {
        if (connection == null || connection.type != SyncConfig.SourceType.POSTGRES) {
            return;
        }
        SyncConfig.ReplicationConfig names = ConfigMerge.replication(connection, job);
        boolean dropSlot = !names.specified.contains("slot");
        boolean dropPublication = !names.specified.contains("publication");
        if (!dropSlot && !dropPublication) {
            return;
        }
        String publication = ReplicationNames.publication(job.name);
        String slot = ReplicationNames.slot(job.name);
        try (Connection jdbc = SourceConnections.open(connection)) {
            if (dropSlot) {
                try (PreparedStatement statement = jdbc.prepareStatement(
                        "SELECT pg_drop_replication_slot(slot_name) FROM pg_replication_slots WHERE slot_name=?")) {
                    statement.setString(1, slot);
                    statement.execute();
                }
                logger.info("[DBSYNCER][{}] dropped PostgreSQL slot [{}]", job.name, slot);
            }
            if (dropPublication) {
                try (Statement statement = jdbc.createStatement()) {
                    statement.execute("DROP PUBLICATION IF EXISTS " + SqlIdentifiers.quote(publication));
                }
                logger.info("[DBSYNCER][{}] dropped PostgreSQL publication [{}]", job.name, publication);
            }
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
            checkGeneratedReplicaIdentity(connection, publication);
            checkKeyInReplicaIdentity(connection);
            checkPartitionedTables();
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

    /** 按当前映射刷新域类型 OID → 基础类型 OID（来自建映射时读的 {@code pg_attribute}/{@code pg_type}）。 */
    public void refreshDomainTypes() {
        for (TableMapping mapping : mappings) {
            for (SourceTable.SourceColumn column : mapping.source().columns) {
                if (column.pgBaseTypeOid != 0 && column.pgBaseTypeOid != column.pgTypeOid) {
                    domainBaseTypes.put(column.pgTypeOid, column.pgBaseTypeOid);
                }
            }
        }
    }

    private void checkWalLevel(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SHOW wal_level")) {
            if (!rs.next() || !"logical".equalsIgnoreCase(rs.getString(1))) {
                throw new SQLException("wal_level must be logical. Set wal_level=logical and restart PostgreSQL.");
            }
        }
    }

    /**
     * PG 18：表在 publication 里时，行标识（replica identity）里有没被发布的生成列，源库上这张表的 UPDATE/DELETE
     * 会直接报错（"Replica identity must not contain unpublished generated columns"）——加进 publication 会让
     * 应用的写入失败。VIRTUAL 生成列不能发布；STORED 生成列只有 publication 设了 {@code publish_generated_columns = stored}
     * 才发布。无主键表的行标识是 FULL（{@code applyReplicaIdentityFull} 会设），包含全部生成列。
     * 在改动源库之前检查，有问题就拒绝启动。
     */
    private void checkGeneratedReplicaIdentity(Connection connection, String publication) throws SQLException {
        String publishedGenerated = "n";
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT pubgencols FROM pg_publication WHERE pubname = ?")) {
            statement.setString(1, publication);
            try (ResultSet rs = statement.executeQuery()) {
                if (rs.next() && rs.getString(1) != null) {
                    publishedGenerated = rs.getString(1);
                }
            }
        }
        for (TableMapping mapping : mappings) {
            SourceTable source = mapping.source();
            String table = SqlIdentifiers.quote(source.schema) + "." + SqlIdentifiers.quote(source.table);
            List<String> offending = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT a.attname, a.attgenerated,"
                            + " c.relreplident = 'f' OR (? AND c.relreplident <> 'i')"
                            + "  OR a.attnum = ANY (SELECT unnest(i.indkey) FROM pg_index i WHERE i.indrelid = c.oid"
                            + "   AND CASE c.relreplident WHEN 'd' THEN i.indisprimary WHEN 'i' THEN i.indisreplident"
                            + "   ELSE false END)"
                            + " FROM pg_class c JOIN pg_attribute a ON a.attrelid = c.oid"
                            + " WHERE c.oid = ?::regclass AND a.attnum > 0 AND NOT a.attisdropped"
                            + " AND a.attgenerated <> '' ORDER BY a.attnum")) {
                statement.setBoolean(1, source.primaryKey.isEmpty());
                statement.setString(2, table);
                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        boolean inIdentity = rs.getBoolean(3);
                        boolean published = "s".equals(rs.getString(2)) && "s".equals(publishedGenerated);
                        if (inIdentity && !published) {
                            offending.add(rs.getString(1) + ("v".equals(rs.getString(2)) ? " (virtual)" : " (stored)"));
                        }
                    }
                }
            }
            if (!offending.isEmpty()) {
                throw new SQLException("table " + source.qualifiedName() + " cannot be replicated: its replica"
                        + " identity contains generated columns " + offending + " that the publication does not"
                        + " publish, and PostgreSQL then rejects UPDATE and DELETE on the table while it is in a"
                        + " publication. " + (source.primaryKey.isEmpty()
                        ? "The table has no primary key, so its replica identity is FULL (every column). "
                        : "")
                        + "Add a primary key (or REPLICA IDENTITY USING INDEX) without generated columns, or"
                        + " exclude the table from the job (STORED columns can also be published with a"
                        + " publication created WITH (publish_generated_columns = stored)). Nothing was changed on"
                        + " the source.");
            }
        }
    }

    /**
     * 目标表按主键（作业级 {@code primaryKey} 覆盖时是覆盖的列）定位行。PG 的 DELETE 只带行标识列，
     * 只改了非标识列的 UPDATE 不带旧行：覆盖的主键不在行标识里时，这些变更在目标上找不到行（DELETE 静默没删）。
     * 在改动源库之前检查，有问题就拒绝启动。无主键表会被设成 FULL（全部列），不用查。
     */
    private void checkKeyInReplicaIdentity(Connection connection) throws SQLException {
        for (TableMapping mapping : mappings) {
            SourceTable source = mapping.source();
            if (source.primaryKey.isEmpty() || !mapping.hasPrimaryKey()) {
                continue;
            }
            List<String> key = new ArrayList<>();
            for (String targetColumn : mapping.target().primaryKey) {
                key.add(mapping.sourceColumnOf(targetColumn));
            }
            String table = SqlIdentifiers.quote(source.schema) + "." + SqlIdentifiers.quote(source.table);
            String identity;
            List<String> identityColumns = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT c.relreplident, a.attname FROM pg_class c"
                            + " LEFT JOIN pg_index i ON i.indrelid = c.oid AND CASE c.relreplident"
                            + "  WHEN 'd' THEN i.indisprimary WHEN 'i' THEN i.indisreplident ELSE false END"
                            + " LEFT JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum = ANY (i.indkey)"
                            + " WHERE c.oid = ?::regclass")) {
                statement.setString(1, table);
                try (ResultSet rs = statement.executeQuery()) {
                    identity = "d";
                    while (rs.next()) {
                        identity = rs.getString(1);
                        if (rs.getString(2) != null) {
                            identityColumns.add(rs.getString(2));
                        }
                    }
                }
            }
            if ("f".equals(identity) || identityColumns.containsAll(key)) {
                continue;
            }
            String sql = "ALTER TABLE " + table + " REPLICA IDENTITY FULL";
            throw new SQLException("table " + source.qualifiedName() + " cannot be replicated with primary key "
                    + key + ": PostgreSQL sends only the replica identity columns " + identityColumns
                    + " for DELETE (and no old row for an UPDATE that leaves them unchanged), so these changes"
                    + " could not find their row in the target. Set a replica identity that contains " + key
                    + " (" + sql + ", or REPLICA IDENTITY USING INDEX on a unique index over those columns),"
                    + " or remove the primaryKey override. Nothing was changed on the source.");
        }
    }

    /**
     * 让 publication 覆盖作业的所有表。已有的 publication 先比对：覆盖了就不改（同步账号不是 publication 和表的
     * 属主时也能用 DBA 预建的 publication），缺表才改。显式配置的 publication 可能和别的订阅共用：只加表、不删表；
     * 自动派生的按作业的表 {@code SET TABLE}。
     *
     * <p>publication 只发部分操作、带行过滤或列清单时，目标会悄悄少数据：拒绝启动。</p>
     */
    private void ensurePublication(Connection connection, String publication) throws SQLException {
        Map<String, String> tables = new LinkedHashMap<>();
        for (TableMapping mapping : mappings) {
            tables.put(mapping.source().schema + "." + mapping.source().table,
                    SqlIdentifiers.quote(mapping.source().schema) + "." + SqlIdentifiers.quote(mapping.source().table));
        }
        if (tables.isEmpty()) {
            throw new SQLException("no target tables for publication");
        }
        boolean explicit = replication.specified.contains("publication");
        String quoted = SqlIdentifiers.quote(publication);
        boolean partitioned = mappings.stream().anyMatch(mapping -> mapping.source().pgPartitions != null);
        Boolean allTables = publicationAllTables(connection, publication);
        if (allTables == null) {
            String sql = "CREATE PUBLICATION " + quoted + " FOR TABLE " + String.join(", ", tables.values())
                    + (partitioned ? " WITH (publish_via_partition_root = true)" : "");
            executePrivileged(connection, sql, "create publication [" + publication + "]", sql);
            logger.info("[DBSYNCER][{}] publication [{}] created: {}", job.name, publication, tables.keySet());
            return;
        }
        // 分区表按根表同步：分区的行事件要按根表发。不按根表发时，流里是各分区的名字，根表的目标收不到增量。
        // 先于覆盖比对：不按根表发时 pg_publication_tables 列的是分区，根表看起来像没发布
        if (partitioned && !publishesViaRoot(connection, publication)) {
            String sql = "ALTER PUBLICATION " + quoted + " SET (publish_via_partition_root = true)";
            if (explicit) {
                // 显式配置的 publication 可能还有别的订阅在用，改它会改变它们收到的表名：不自动改
                throw new SQLException("publication [" + publication + "] does not publish partitioned tables"
                        + " through their root, so changes would arrive under the partition names and the job"
                        + " (which syncs the partitioned table as one table) would miss them. Run " + sql
                        + " (it changes what every subscriber of this publication receives), or use a"
                        + " publication of its own.");
            }
            executePrivileged(connection, sql, "update publication [" + publication + "]", sql);
            logger.info("[DBSYNCER][{}] publication [{}] now publishes partitioned tables through their root",
                    job.name, publication);
        }
        Set<String> published = publishedTables(connection, publication);
        List<String> missing = new ArrayList<>();
        for (Map.Entry<String, String> table : tables.entrySet()) {
            if (!published.contains(table.getKey())) {
                missing.add(table.getValue());
            }
        }
        boolean extra = published.stream().anyMatch(table -> !tables.containsKey(table));
        if (missing.isEmpty() && (explicit || allTables || !extra)) {
            logger.info("[DBSYNCER][{}] publication [{}] already covers {}", job.name, publication, tables.keySet());
            return;
        }
        String sql = explicit || allTables
                ? "ALTER PUBLICATION " + quoted + " ADD TABLE " + String.join(", ", missing)
                : "ALTER PUBLICATION " + quoted + " SET TABLE " + String.join(", ", tables.values());
        executePrivileged(connection, sql, "update publication [" + publication + "]", sql);
        logger.info("[DBSYNCER][{}] publication [{}] updated: {}", job.name, publication, tables.keySet());
    }

    /** publication 不存在返回 null；存在时返回是否 {@code FOR ALL TABLES}。只发部分操作的直接报错。 */
    private static boolean publishesViaRoot(Connection connection, String publication) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT pubviaroot FROM pg_publication WHERE pubname = ?")) {
            statement.setString(1, publication);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    /**
     * 分区表：无主键的不支持——PG 按每个分区自己的行标识决定 UPDATE/DELETE 带不带旧行，每个新分区都得先设好
     * {@code REPLICA IDENTITY FULL}，否则源库拒绝它的 UPDATE/DELETE。外部表分区的变更不在 WAL 里。
     */
    private void checkPartitionedTables() throws SQLException {
        for (TableMapping mapping : mappings) {
            SourceTable source = mapping.source();
            if (source.pgPartitions == null) {
                continue;
            }
            if (source.primaryKey.isEmpty()) {
                throw new SQLException("partitioned table " + source.qualifiedName() + " has no primary key."
                        + " PostgreSQL uses each partition's own replica identity, so every partition (including"
                        + " ones created later) would need REPLICA IDENTITY FULL before its first UPDATE or DELETE,"
                        + " or the source rejects them. Add a primary key, or exclude the table."
                        + " Nothing was changed on the source.");
            }
            List<String> foreign = new ArrayList<>();
            for (SourceTable.PgPartition partition : source.pgPartitions.values()) {
                if (partition.foreign()) {
                    foreign.add(partition.name());
                }
            }
            if (!foreign.isEmpty()) {
                throw new SQLException("partitioned table " + source.qualifiedName() + " has foreign-table"
                        + " partitions " + foreign + "; their changes are not in the WAL. Exclude the table."
                        + " Nothing was changed on the source.");
            }
        }
    }

    private Boolean publicationAllTables(Connection connection, String publication) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT puballtables, pubinsert, pubupdate, pubdelete, pubtruncate FROM pg_publication"
                        + " WHERE pubname=?")) {
            statement.setString(1, publication);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                if (!rs.getBoolean(2) || !rs.getBoolean(3) || !rs.getBoolean(4) || !rs.getBoolean(5)) {
                    throw new SQLException("publication [" + publication + "] does not publish all of insert,"
                            + " update, delete and truncate; the target would silently miss changes."
                            + " Run ALTER PUBLICATION " + SqlIdentifiers.quote(publication)
                            + " SET (publish = 'insert, update, delete, truncate').");
                }
                return rs.getBoolean(1);
            }
        }
    }

    /**
     * publication 覆盖的表（含 {@code FOR TABLES IN SCHEMA} / {@code FOR ALL TABLES} 展开的）。作业的表带行过滤或
     * 列清单时直接报错：目标会悄悄少行少列，之后加的列也不会被发布。
     */
    private Set<String> publishedTables(Connection connection, String publication) throws SQLException {
        Set<String> result = new java.util.LinkedHashSet<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT t.schemaname, t.tablename, t.rowfilter IS NOT NULL,"
                        + " EXISTS (SELECT 1 FROM pg_publication_rel r JOIN pg_publication p ON p.oid = r.prpubid"
                        + "  WHERE p.pubname = t.pubname AND r.prrelid = format('%I.%I', t.schemaname, t.tablename)"
                        + "::regclass AND r.prattrs IS NOT NULL)"
                        + " FROM pg_publication_tables t WHERE t.pubname = ?")) {
            statement.setString(1, publication);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    String table = rs.getString(1) + "." + rs.getString(2);
                    result.add(table);
                    if (!jobTable(table)) {
                        continue;
                    }
                    if (rs.getBoolean(3)) {
                        throw new SQLException("publication [" + publication + "] has a row filter on " + table
                                + "; the target would silently miss rows. Remove the WHERE clause from the"
                                + " publication.");
                    }
                    if (rs.getBoolean(4)) {
                        throw new SQLException("publication [" + publication + "] has a column list on " + table
                                + "; the target would silently miss columns. Publish the table without a column"
                                + " list.");
                    }
                }
            }
        }
        return result;
    }

    private boolean jobTable(String table) {
        for (TableMapping mapping : mappings) {
            if ((mapping.source().schema + "." + mapping.source().table).equals(table)) {
                return true;
            }
        }
        return false;
    }

    /** 执行要求属主权限的语句；权限不足时报出要请 DBA 执行的语句。 */
    private void executePrivileged(Connection connection, String sql, String what, String dbaSql)
            throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException e) {
            if (!"42501".equals(e.getSQLState())) {
                throw e;
            }
            throw new SQLException("cannot " + what + ": " + e.getMessage() + ". The sync user must own the"
                    + " tables (and the publication), or their owner must run: " + dbaSql
                    + (replication.specified.contains("publication") || !what.contains("publication") ? ""
                    : " (then set replication.publication to that name)"), e.getSQLState(), e);
        }
    }

    /**
     * 无主键表没有稳定行标识，PG 不会为 UPDATE/DELETE 提供 before image；设为 FULL 让逻辑复制
     * 至少能下发旧行。已经是 FULL 的不再改（同步账号不是表属主时，由 DBA 事先设好）。
     * 作业级 {@code primaryKey} 覆盖不影响这里：它不是 PG 的行标识。
     */
    private void applyReplicaIdentityFull(Connection connection) throws SQLException {
        for (TableMapping mapping : mappings) {
            if (!mapping.source().primaryKey.isEmpty()) {
                continue;
            }
            String table = SqlIdentifiers.quote(mapping.source().schema) + "."
                    + SqlIdentifiers.quote(mapping.source().table);
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT relreplident FROM pg_class WHERE oid = ?::regclass")) {
                statement.setString(1, table);
                try (ResultSet rs = statement.executeQuery()) {
                    if (rs.next() && "f".equals(rs.getString(1))) {
                        continue;
                    }
                }
            }
            String sql = "ALTER TABLE " + table + " REPLICA IDENTITY FULL";
            executePrivileged(connection, sql, "set REPLICA IDENTITY FULL on " + mapping.source().qualifiedName()
                    + " (a table without a primary key)", sql);
            logger.info("[DBSYNCER][{}] set REPLICA IDENTITY FULL on {}",
                    job.name, mapping.source().qualifiedName());
        }
    }

    private long ensureSlot(String slot, long resumeLsn) throws SQLException {
        try (Connection connection = openJdbc()) {
            String invalidated = slotInvalidation(connection, slot);
            if (invalidated != null) {
                if (resumeLsn > 0) {
                    throw new SQLException(invalidatedMessage(slot, invalidated));
                }
                // resync：失效的槽再也读不出变更，删掉重建
                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT pg_drop_replication_slot(?)")) {
                    statement.setString(1, slot);
                    statement.execute();
                }
                logger.warn("[DBSYNCER][{}] dropped invalidated replication slot [{}] ({}) for resync",
                        job.name, slot, invalidated);
            }
            Long existing = existingSlotLsn(connection, slot);
            if (existing != null) {
                if (resumeLsn > 0 && existing > resumeLsn) {
                    throw new SQLException("replication slot [" + slot + "] is at "
                            + LogSequenceNumber.valueOf(existing).asString()
                            + ", ahead of checkpoint LSN "
                            + LogSequenceNumber.valueOf(resumeLsn).asString()
                            + "; refusing to skip WAL. Run resync. (Usually the target was restored from an"
                            + " older copy or another client consumed the slot. It can also follow a crash of"
                            + " this process right after an idle period, when the JDBC driver had confirmed WAL"
                            + " without job transactions before the checkpoint caught up.)");
                }
                logger.info("[DBSYNCER][{}] reusing replication slot [{}] at {}", job.name, slot,
                        LogSequenceNumber.valueOf(existing).asString());
                alignFailover(connection, slot);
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
                if (replication.failover) {
                    setFailover(replicationConn, slot, true);
                }
                logger.info("[DBSYNCER][{}] replication slot [{}] created at {}", job.name, slot,
                        consistent.asString());
                return consistent.asLong();
            }
        }
    }

    /** 已有的槽与 {@code replication.failover} 不一致时改过来（槽此时不活动）；改不了只告警。 */
    private void alignFailover(Connection connection, String slot) {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT failover FROM pg_replication_slots WHERE slot_name=?")) {
            statement.setString(1, slot);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next() || rs.getBoolean(1) == replication.failover) {
                    return;
                }
            }
            try (Connection replicationConn = openReplication()) {
                setFailover(replicationConn, slot, replication.failover);
            }
        } catch (SQLException e) {
            logger.warn("[DBSYNCER][{}] cannot set failover={} on replication slot [{}]: {}",
                    job.name, replication.failover, slot, e.getMessage());
        }
    }

    /**
     * {@code ALTER_REPLICATION_SLOT ... (FAILOVER ...)}（PG 17+，复制协议命令）。failover 槽在备库开了
     * {@code sync_replication_slots} 时同步到备库，切换后新主库上有这个槽，作业按检查点续传。
     */
    private void setFailover(Connection replicationConn, String slot, boolean failover) throws SQLException {
        try (Statement statement = replicationConn.createStatement()) {
            statement.execute("ALTER_REPLICATION_SLOT " + SqlIdentifiers.quote(slot) + " (FAILOVER "
                    + failover + ")");
        }
        logger.info("[DBSYNCER][{}] replication slot [{}] failover={}", job.name, slot, failover);
    }

    /**
     * 复制槽失效原因（{@code pg_replication_slots.invalidation_reason}）：{@code wal_removed}
     * （超过 {@code max_slot_wal_keep_size}）、{@code idle_timeout}（PG 18 {@code idle_replication_slot_timeout}）、
     * {@code rows_removed}/{@code wal_level_insufficient}（备库上）。槽不存在或没失效返回 null。
     * 快要失效（{@code wal_status = 'unreserved'}）时记 WARN。
     */
    private String slotInvalidation(Connection connection, String slot) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT invalidation_reason, wal_status, safe_wal_size FROM pg_replication_slots WHERE slot_name=?")) {
            statement.setString(1, slot);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                if (rs.getString(1) != null) {
                    return rs.getString(1);
                }
                if ("lost".equals(rs.getString(2))) {
                    return "wal_removed";
                }
                if ("unreserved".equals(rs.getString(2))) {
                    logger.warn("[DBSYNCER][{}] replication slot [{}] holds more WAL than max_slot_wal_keep_size"
                            + " (wal_status=unreserved, safe_wal_size={}); it will be invalidated at the next"
                            + " checkpoint unless the job catches up", job.name, slot, rs.getString(3));
                }
                return null;
            }
        }
    }

    private static String invalidatedMessage(String slot, String reason) {
        String why = switch (reason) {
            case "wal_removed" -> "the job fell more than max_slot_wal_keep_size behind and PostgreSQL removed"
                    + " the WAL it still needed";
            case "idle_timeout" -> "the slot stayed inactive longer than idle_replication_slot_timeout";
            default -> "invalidation_reason=" + reason;
        };
        return "replication slot [" + slot + "] was invalidated by PostgreSQL (" + reason + "): " + why
                + ". The changes after the checkpoint can no longer be read; restart the job with resync=true"
                + " (it drops and recreates the slot).";
    }

    /**
     * 读取时报槽不可用：运行中被失效（walsender 被终止，重连时 START_REPLICATION 报错），或者槽不在了
     * （切换到没有同步这个槽的备库）。换成带 resync 提示的错误，不再重连。
     */
    private SQLException invalidatedSlotError(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            String message = current.getMessage();
            if (message != null && message.contains("replication slot \"") && message.contains("does not exist")) {
                return new SQLException("replication slot [" + replication.slot + "] does not exist on the source"
                        + " any more. After a failover the new primary has the slot only if it is a failover slot"
                        + " (replication.failover, the default) synced by sync_replication_slots on the standby"
                        + " before the promotion. The changes after the checkpoint can no longer be read;"
                        + " restart the job with resync=true.", error);
            }
            if (message != null && message.contains("can no longer access replication slot")) {
                String reason = "unknown";
                try (Connection connection = openProbeJdbc()) {
                    String found = slotInvalidation(connection, replication.slot);
                    if (found != null) {
                        reason = found;
                    }
                } catch (SQLException e) {
                    logger.debug("[DBSYNCER][{}] cannot read the slot state: {}", job.name, e.getMessage());
                }
                return new SQLException(invalidatedMessage(replication.slot, reason), error);
            }
        }
        return null;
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
    public void startWal(long startLsn, BatchConsumer consumer, SchemaFollower follower) throws Exception {
        this.follower = follower;
        refreshDomainTypes();
        long lsn = startLsn;
        int failures = 0;
        ownBackendPids.clear();
        connectedOnce = false;
        while (!stopped && !Thread.currentThread().isInterrupted()) {
            long connectedAt = 0;
            try {
                try (Connection replicationConn = openReplication()) {
                    replicationConnection = replicationConn;
                    PGConnection pg = replicationConn.unwrap(PGConnection.class);
                    replicationBackendPid = pg.getBackendPID();
                    ownBackendPids.add(replicationBackendPid);
                    ChainedLogicalStreamBuilder builder = pg.getReplicationAPI()
                            .replicationStream()
                            .logical()
                            .withSlotName(replication.slot)
                            .withSlotOption("proto_version", 1)
                            .withSlotOption("publication_names", replication.publication)
                            .withSlotOption("messages", true)
                            .withStartPosition(LogSequenceNumber.valueOf(lsn))
                            .withStatusInterval(statusIntervalMillis(), TimeUnit.MILLISECONDS);
                    stream = builder.start();
                    connectedOnce = true;
                    sentFeedbackLsn = 0;
                    lastDataReceiveLsn = stream.getLastReceiveLSN().asLong();
                    connectedAt = System.currentTimeMillis();
                    logger.info("[DBSYNCER][{}] logical replication started at {} (slot={}, publication={})",
                            job.name, LogSequenceNumber.valueOf(lsn).asString(), replication.slot,
                            replication.publication);
                    // 停机期间（或上次连接之后）没有 DML 的表的结构变化：比对一次目录，有变化就写标记消息
                    synchronized (markerLock) {
                        markerNonce = null;
                    }
                    checkSourceSchema();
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
                SQLException invalidated = invalidatedSlotError(e);
                if (invalidated != null) {
                    throw invalidated;
                }
                String holder = slotInUse(e) ? takeOverSlot() : null;
                if (holder == null && !isConnectionFailure(e)) {
                    throw e;
                }
                long stable = connectedAt == 0 ? 0 : System.currentTimeMillis() - connectedAt;
                if (stable >= 10_000) {
                    failures = 0;
                }
                failures++;
                if (failures > reconnect.maxAttempts) {
                    if (holder != null && !holder.isEmpty()) {
                        throw new SQLException("replication slot " + replication.slot + " is in use by " + holder
                                + ". Only one process can read a slot; stop the other reader (or let PostgreSQL"
                                + " drop its connection after wal_sender_timeout) and start the job again", e);
                    }
                    throw new SQLException("PostgreSQL replication failed after " + failures + " attempts", e);
                }
                if ("".equals(holder)) {
                    // 刚终止了本作业以前的连接：马上重连，不等重连间隔
                    beforeReconnect.flush();
                    lsn = appliedLsn > 0 ? appliedLsn : lsn;
                    continue;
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

    /** 本次运行用过的复制后端：断线后服务端可能还留着，重连时占着槽。 */
    private final Set<Integer> ownBackendPids = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 本次运行是否连上过：之后槽被本作业的别的连接占着，多半是接手的新主节点，不去抢。 */
    private volatile boolean connectedOnce;

    /** SQLSTATE 55006（object_in_use）："replication slot ... is active for PID n"：槽正被另一个连接读着。 */
    static boolean slotInUse(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof SQLException sql && "55006".equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 槽被占着时：占用者是本作业的复制连接（{@code application_name} 相同）就终止它。
     * 那是本作业以前的一次运行，还没断开：被冻住（SIGSTOP、长 GC、网络分区）的旧主节点，或者进程没了、
     * TCP 还挂着的连接。PostgreSQL 要等 {@code wal_sender_timeout}（默认 60 秒）收不到回应才断开它，
     * 在那之前新主节点接不上。旧主节点的写入在湖里已被 fence，终止它的复制连接只是让它早点停下。
     *
     * <p>只在两种情况下终止：本次运行还没连上过（刚接手）；或者占用者是本次运行自己以前的连接（断线后服务端残留）。
     * 连上过之后槽被本作业的另一个连接占着，多半是旧主节点恢复后、发现自己降级之前，新主节点已经接手：
     * 这时不抢，按重连间隔等，免得两边来回终止对方。</p>
     *
     * @return 空串：终止了，可以马上重连；非空：占用者的描述（不是本作业，或终止不了），按重连间隔重试
     */
    private String takeOverSlot() {
        try (Connection connection = openProbeJdbc();
             PreparedStatement statement = connection.prepareStatement("SELECT s.active_pid, a.application_name,"
                     + " a.client_addr::text, a.backend_start FROM pg_replication_slots s LEFT JOIN pg_stat_activity a"
                     + " ON a.pid = s.active_pid WHERE s.slot_name = ?")) {
            statement.setString(1, replication.slot);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next() || rs.getObject(1) == null) {
                    return "";
                }
                int pid = rs.getInt(1);
                String application = rs.getString(2);
                String holder = "PID " + pid + " (application_name " + application + ", client "
                        + rs.getString(3) + ", connected at " + rs.getString(4) + ")";
                if (!("slackerdb-dbsyncer/" + job.name).equals(application)) {
                    logger.warn("[DBSYNCER][{}] replication slot {} is in use by {}, which is not this job",
                            job.name, replication.slot, holder);
                    return holder;
                }
                if (connectedOnce && !ownBackendPids.contains(pid)) {
                    logger.warn("[DBSYNCER][{}] replication slot {} is in use by another connection of this job, {};"
                            + " not taking it over (another node may have taken over this job)",
                            job.name, replication.slot, holder);
                    return holder;
                }
                try (PreparedStatement terminate = connection.prepareStatement("SELECT pg_terminate_backend(?)")) {
                    terminate.setInt(1, pid);
                    try (ResultSet done = terminate.executeQuery()) {
                        if (done.next() && done.getBoolean(1)) {
                            logger.warn("[DBSYNCER][{}] replication slot {} was held by an earlier connection of this"
                                    + " job, {}; terminated it (a former primary that has not disconnected yet)",
                                    job.name, replication.slot, holder);
                            sleep(200);
                            return "";
                        }
                    }
                }
                return holder;
            }
        } catch (SQLException e) {
            logger.warn("[DBSYNCER][{}] replication slot {} is in use and the holder cannot be terminated: {}",
                    job.name, replication.slot, e.getMessage());
            return "another connection (" + e.getMessage() + ")";
        }
    }

    private int statusIntervalMillis() {
        long value = Math.max(100, replication.statusIntervalMs);
        return (int) Math.min(Integer.MAX_VALUE, value);
    }

    private void readLoop(BatchConsumer consumer) throws Exception {
        PgOutputDecoder decoder = new PgOutputDecoder(domainBaseTypes, moneyScale);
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
            // 非阻塞读 + 空闲时短睡：驱动的 read() 阻塞时一直持有连接锁，别的线程发反馈（forceUpdateStatus）
            // 要等到下一条消息到达才能拿到锁——空闲源库上可能是几十秒，期间 flusher 线程（周期比对、空闲推进）全被卡住。
            // 所以反馈只在读线程上发（sendFeedback），readPending 里驱动也照常处理 keepalive、按 statusInterval 发状态。
            sendFeedback(current);
            ByteBuffer buffer = current.readPending();
            if (buffer == null) {
                if (!sleep(IDLE_POLL_MS)) {
                    return;
                }
                continue;
            }
            lastDataReceiveLsn = current.getLastReceiveLSN().asLong();
            char messageType = (char) (buffer.get() & 0xFF);
            long[] commitEndLsn = {0};
            long[] markerLsn = {0};
            @SuppressWarnings("unchecked")
            Map<String, SchemaChange>[] markerFollow = (Map<String, SchemaChange>[]) new Map<?, ?>[1];
            PgOutputDecoder.Callback callback = new PgOutputDecoder.Callback() {
                @Override
                public void onInsert(PgOutputDecoder.RelationInfo relation, Map<String, Object> after) {
                    transactionTables.add(tableKey(relation));
                    events.add(ChangeEvent.insert(relation.schema, relation.table, after, pendingCommitTime));
                }

                @Override
                public void onUpdate(PgOutputDecoder.RelationInfo relation, Map<String, Object> before,
                                     Map<String, Object> after, Set<String> missing) {
                    if (requireBeforeImage(relation, "UPDATE")) {
                        return;
                    }
                    transactionTables.add(tableKey(relation));
                    events.add(ChangeEvent.update(relation.schema, relation.table, before, after, missing,
                            pendingCommitTime));
                }

                @Override
                public void onDelete(PgOutputDecoder.RelationInfo relation, Map<String, Object> before) {
                    if (requireBeforeImage(relation, "DELETE")) {
                        return;
                    }
                    transactionTables.add(tableKey(relation));
                    events.add(ChangeEvent.delete(relation.schema, relation.table, before, pendingCommitTime));
                }

                @Override
                public void onRelation(PgOutputDecoder.RelationInfo relation) {
                    validateRelation(relation);
                }

                @Override
                public void onTruncate(List<PgOutputDecoder.RelationInfo> relations, boolean cascade) {
                    for (PgOutputDecoder.RelationInfo relation : relations) {
                        transactionTables.add(tableKey(relation));
                        events.add(ChangeEvent.truncate(relation.schema, relation.table, pendingCommitTime));
                        followPartitionedTruncate(relation);
                    }
                }

                @Override
                public void onBegin(long finalLsn, long commitTimeMillis, long xid) {
                    // 事务最终 LSN；检查点用 Commit 的 end LSN（与它一致）。
                    // 提交时间在 Begin 里就有：事件时间（表状态的 last_event_at）与 lag 秒数都用它。
                    pendingCommitTime = commitTimeMillis;
                    pendingXid = xid;
                    transactionChanges.clear();
                    transactionTables.clear();
                }

                @Override
                public void onMessage(long lsn, boolean transactional, String prefix, byte[] content) {
                    if (!transactional && MARKER_PREFIX.equals(prefix)) {
                        Map<String, SchemaChange> changes =
                                takeMarker(new String(content, java.nio.charset.StandardCharsets.UTF_8));
                        if (changes != null) {
                            markerLsn[0] = lsn;
                            markerFollow[0] = changes;
                        }
                    }
                }

                @Override
                public void onCommit(long endLsn) {
                    commitEndLsn[0] = endLsn;
                }
            };
            decoder.decode(messageType, buffer, callback);
            if (markerFollow[0] != null) {
                // 非事务消息在事务之间解码：之前提交的事务都已交给 JobRuntime
                if (!follower.follow(null, new ArrayList<>(markerFollow[0].values()), TxPosition.pg(markerLsn[0]))) {
                    logger.info("[DBSYNCER][{}] source schema changed again after the marker; checking again",
                            job.name);
                    checkSourceSchema();
                }
                continue;
            }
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
                if (transactionChanges.isEmpty()) {
                    consumer.accept(batch);
                } else {
                    List<SchemaChange> changes = new ArrayList<>(transactionChanges.values());
                    transactionChanges.clear();
                    follower.follow(batch, changes, batch.position());
                }
            }
        }
    }

    /**
     * 源库空闲时可以确认到的位置：keepalive 把接收位置推过了最后一条数据消息（walsender 已解码完这之前的全部 WAL，
     * 之前提交的事务都已交给 JobRuntime），返回这个位置；否则 0。
     *
     * <p>只有作业之外的 WAL（别的库、checkpoint 记录、关机检查点）时没有任何事务可确认，槽的 confirmed_flush 就一直
     * 停在最后一个事务：主库 {@code pg_ctl stop -m fast} 要等 walsender 确认关机检查点，会卡到 {@code wal_sender_timeout}。
     * JobRuntime 先写一个只含位点的检查点、再 ACK。读线程恰好刚读到下一个事务的第一条消息时，这里拿到的是那条消息的
     * 位置，不晚于那个事务的提交，确认它仍然安全。</p>
     */
    public long idleReceivedLsn() {
        PGReplicationStream current = stream;
        if (current == null || pendingPause != null) {
            return 0;
        }
        long received = current.getLastReceiveLSN().asLong();
        return received > lastDataReceiveLsn && received > appliedLsn ? received : 0;
    }

    /**
     * 驱动自己推进过的 flush 位置。pgjdbc（42.7.2）处理 keepalive 时，客户端确认的位置不早于最后一条消息的起点，
     * 就把 flush 推到服务器位置并随状态包发出去——槽于是越过检查点，重启时"槽在检查点之前"的校验会误报。
     * 这个位置之前的消息都已确认过（没有作业的事务），JobRuntime 把检查点跟到这里；连接关闭后返回关闭时的值。
     */
    public long driverFlushedLsn() {
        PGReplicationStream current = stream;
        return current != null ? current.getLastFlushedLSN().asLong() : closedFlushedLsn;
    }

    /** 空闲确认的间隔：{@code statusIntervalMs}，至少 1 秒（每次都是一次目标写入）。 */
    public long idleAdvanceIntervalMs() {
        return Math.max(1000, replication.statusIntervalMs);
    }

    /**
     * 目标批提交/检查点完成后由 JobRuntime 调用，避免提前 ACK 未落盘事务。只记下位置，由读线程发出去
     * （{@link #sendFeedback}）：在别的线程上调驱动的 forceUpdateStatus 会等读线程手里的连接锁。
     */
    public void acknowledge(long lsn) {
        if (lsn > appliedLsn) {
            appliedLsn = lsn;
        }
    }

    /** 读线程上每读一次调用一次：确认位置变了才发（每个批次一次），忙的时候也照常推进槽。 */
    private void sendFeedback(PGReplicationStream current) {
        long lsn = appliedLsn;
        if (lsn <= 0 || lsn <= sentFeedbackLsn) {
            return;
        }
        try {
            LogSequenceNumber number = LogSequenceNumber.valueOf(lsn);
            current.setAppliedLSN(number);
            current.setFlushedLSN(number);
            current.forceUpdateStatus();
            sentFeedbackLsn = lsn;
        } catch (Exception e) {
            logger.debug("[DBSYNCER][{}] feedback failed: {}", job.name, e.getMessage());
        }
    }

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
     * <p>与已知结构（检查点时刻保存的）不同时，记下这个变化，在事务提交时跟随（{@link SchemaFollower}）：
     * 事务里这条消息之后的行事件已经是新结构。消息一致时再比一次源库目录：删一列再加回同名同类型的列，
     * 消息看不出来，只有列号变了。改表名跟随不了，直接暂停。</p>
     */
    private void validateRelation(PgOutputDecoder.RelationInfo relation) {
        TableMapping mapping = mappingFor(relation);
        if (mapping == null) {
            return;
        }
        SourceTable known = mapping.source();
        SourceTable stream = PgSchemaCheck.relationShape(known, relation);
        List<String> differences = PgSchemaCheck.differences(known, stream);
        Set<String> changed = new java.util.LinkedHashSet<>();
        if (!differences.isEmpty()) {
            String reason = PgSchemaCheck.unfollowable(known, stream);
            if (reason != null) {
                throw new SyncPauseException(PgSchemaCheck.pauseMessage(known.qualifiedName(), List.of(reason),
                        "in the WAL stream"));
            }
            changed.addAll(PgSchemaCheck.changedColumns(known, stream));
        }
        // 消息里没有列号：同名同类型、列号变了的列（删了再加回，已有行的值被换掉）只能从目录看出来；生成列标记也是
        try (Connection connection = openProbeJdbc()) {
            SourceTable catalog = PgSchemaCheck.catalogShape(connection, known);
            if (catalog != null) {
                for (SourceTable.SourceColumn column : stream.columns) {
                    SourceTable.SourceColumn now = catalog.column(column.name);
                    SourceTable.SourceColumn before = known.column(column.name);
                    // 生成列变成普通列（DROP EXPRESSION，已有行保留算好的值）：消息里的生成列标记是从已知结构抄来的，看不出来
                    if (now != null && before != null && before.generated && !now.generated) {
                        changed.add(column.name);
                        continue;
                    }
                    if (now != null && before != null && now.name.equals(column.name)
                            && now.pgTypeOid == column.pgTypeOid && now.pgTypmod == column.pgTypmod
                            && before.pgAttnum != 0 && now.pgAttnum != before.pgAttnum) {
                        changed.add(column.name);
                    }
                }
            }
        } catch (SQLException e) {
            // 下一次周期比对（schemaCheckIntervalMs）会再查
            logger.warn("[DBSYNCER][{}] cannot check the catalog of {}: {}", job.name, known.qualifiedName(),
                    e.getMessage());
        }
        SchemaChange previous = transactionChanges.get(mapping.sourceKey());
        long rowsBeforeXid = previous != null || transactionTables.contains(mapping.sourceKey()) ? 0 : pendingXid;
        if (previous != null) {
            // 一个事务里同一张表改了几次：回填每一次变过的列
            changed.addAll(previous.changed());
        } else if (changed.isEmpty() && differences.isEmpty()) {
            return;
        }
        transactionChanges.put(mapping.sourceKey(),
                new SchemaChange(mapping.sourceKey(), stream, changed, null, rowsBeforeXid,
                        previous == null ? 0 : previous.truncateXid()));
    }

    /** TRUNCATE 分区表（根表）：分区换了 relfilenode；提交时跟随（保存新的），见 {@link SchemaChange#truncateXid}。 */
    private void followPartitionedTruncate(PgOutputDecoder.RelationInfo relation) {
        TableMapping mapping = mappingFor(relation);
        if (mapping == null || mapping.source().pgPartitions == null) {
            return;
        }
        SchemaChange previous = transactionChanges.get(mapping.sourceKey());
        transactionChanges.put(mapping.sourceKey(), previous != null
                ? new SchemaChange(previous.tableKey(), previous.stream(), previous.changed(), previous.expected(),
                previous.rowsBeforeXid(), pendingXid)
                : new SchemaChange(mapping.sourceKey(), mapping.source(), new java.util.LinkedHashSet<>(), null, 0,
                pendingXid));
    }

    private String tableKey(PgOutputDecoder.RelationInfo relation) {
        TableMapping mapping = mappingFor(relation);
        return mapping == null ? (relation.schema + "." + relation.table).toLowerCase(Locale.ROOT) : mapping.sourceKey();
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
     * 比对所有表的源库目录与已知结构（读线程每次连上时一次，之后 JobRuntime 按
     * {@code replication.schemaCheckIntervalMs} 周期调用）。改了结构却一直没有 DML 的表，流里不会有 Relation 消息，
     * 只能这样发现。
     *
     * <p>不能马上跟随：流可能还没读到这个 DDL，之后还有按旧结构编码的行事件，先回填再应用它们会用旧值覆盖
     * DDL 改写过的值。所以写一条标记消息（{@code pg_logical_emit_message}，在 DDL 之后进 WAL），流读到它时
     * DDL 之前提交的事务都已经读完，再跟随（{@link #onMarker}）。跟随不了的变化（删表、改表名、主键变化）直接暂停；
     * {@code read()} 在没有新消息时一直阻塞，所以终止复制连接把读线程叫醒。</p>
     */
    public void checkSourceSchema() {
        if (pendingPause != null || stopped) {
            return;
        }
        Map<String, SchemaChange> found = new java.util.LinkedHashMap<>();
        StringBuilder signature = new StringBuilder();
        try (Connection connection = openProbeJdbc()) {
            for (TableMapping mapping : mappings) {
                SourceTable known = mapping.source();
                SourceTable catalog = PgSchemaCheck.catalogShape(connection, known);
                List<String> differences = PgSchemaCheck.differences(known, catalog);
                if (differences.isEmpty()) {
                    continue;
                }
                String reason = PgSchemaCheck.unfollowable(known, catalog);
                if (reason == null) {
                    // 分区换了 relfilenode 不在这里判断：流可能还没读到 TRUNCATE 根表的事务；随标记一起跟随时再判断
                    List<String> issues = PgSchemaCheck.partitionIssues(connection, known, catalog,
                            PgSchemaCheck.STREAM_NOT_READ);
                    reason = issues.isEmpty() ? null : String.join("; ", issues);
                }
                if (reason != null) {
                    pendingPause = PgSchemaCheck.pauseMessage(known.qualifiedName(), List.of(reason), "on the source");
                    logger.warn("[DBSYNCER][{}] {}", job.name, pendingPause);
                    abortReplication();
                    return;
                }
                found.put(mapping.sourceKey(), new SchemaChange(mapping.sourceKey(), null,
                        PgSchemaCheck.changedColumns(known, catalog), catalog, ALL_ROWS, 0));
                signature.append(mapping.sourceKey()).append(differences).append('\n');
            }
            String nonce;
            synchronized (markerLock) {
                if (found.isEmpty()) {
                    markerChanges = Map.of();
                    markerSignature = null;
                    markerNonce = null;
                    return;
                }
                if (markerNonce != null && signature.toString().equals(markerSignature)) {
                    return; // 已经在等这条标记
                }
                nonce = java.util.UUID.randomUUID().toString();
                markerChanges = found;
                markerSignature = signature.toString();
                markerNonce = nonce;
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT pg_logical_emit_message(false, ?, ?, true)")) {
                statement.setString(1, MARKER_PREFIX);
                statement.setString(2, job.name + ":" + nonce);
                statement.execute();
            }
            logger.info("[DBSYNCER][{}] source schema changed on the source: {}; following it when the WAL stream"
                    + " reaches marker {}", job.name, signature.toString().trim().replace('\n', ' '), nonce);
        } catch (SQLException e) {
            logger.warn("[DBSYNCER][{}] schema check failed: {}", job.name, e.getMessage());
        }
    }

    /**
     * 流读到了标记消息：在它之前提交的事务都已读完（并已交给 JobRuntime），取出要跟随的变化。
     * 返回 null 表示不是本作业当前等的标记（别的作业的，或者重连后重写了标记、这条已经过时）。
     */
    private Map<String, SchemaChange> takeMarker(String content) {
        synchronized (markerLock) {
            if (markerNonce == null || !content.equals(job.name + ":" + markerNonce)) {
                return null;
            }
            Map<String, SchemaChange> changes = markerChanges;
            markerChanges = Map.of();
            markerSignature = null;
            markerNonce = null;
            return changes;
        }
    }

    /**
     * 启动续传前比对检查点时刻保存的结构与源库当前目录，返回跟随不了的变化（删表、改表名、主键变化），空表示可以续传。
     * 能跟随的变化不在这里处理：读线程连上后比对目录、写标记消息，流读到它时再跟随（见 {@link #checkSourceSchema}）。
     */
    public static List<String> unfollowableCheckpointChanges(Connection connection,
                                                            java.util.Collection<SourceTable> layouts)
            throws SQLException {
        List<String> result = new ArrayList<>();
        for (SourceTable layout : layouts) {
            SourceTable catalog = PgSchemaCheck.catalogShape(connection, layout);
            String reason = PgSchemaCheck.unfollowable(layout, catalog);
            if (reason != null) {
                result.add(layout.qualifiedName() + ": " + reason);
                continue;
            }
            // 停机期间 TRUNCATE 了根表时分区也换了 relfilenode，而那个 TRUNCATE 在检查点之后的流里：这里不判断，
            // 读线程连上后比对目录、随标记消息判断（checkSourceSchema）
            for (String issue : PgSchemaCheck.partitionIssues(connection, layout, catalog,
                    PgSchemaCheck.STREAM_NOT_READ)) {
                result.add(layout.qualifiedName() + ": " + issue);
            }
        }
        return result;
    }

    /**
     * 回填：从源库读当前的主键列和要回填的列（{@code columns}，源列名），按快照同样的方式转换值。
     * 单条语句，读到的是语句开始时的一致状态。
     */
    public long readColumns(Connection connection, TableMapping mapping, List<String> columns,
                            SyncConfig.SnapshotConfig snapshot, TableSnapshotReader.RowConsumer consumer)
            throws Exception {
        StringBuilder sql = new StringBuilder("SELECT ");
        for (int i = 0; i < columns.size(); i++) {
            sql.append(i > 0 ? ", " : "").append(SqlIdentifiers.quote(columns.get(i)));
        }
        sql.append(" FROM ").append(SqlIdentifiers.quote(mapping.source().schema)).append('.')
                .append(SqlIdentifiers.quote(mapping.source().table));
        boolean previous = connection.getAutoCommit();
        connection.setAutoCommit(false); // 驱动只在事务里按 fetchSize 分批取
        try {
            return TableSnapshotReader.read(connection, ref(mapping), sql.toString(), snapshot.fetchSize, true,
                    snapshotValues(mapping), consumer);
        } finally {
            connection.rollback();
            connection.setAutoCommit(previous);
        }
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
            closedFlushedLsn = current.getLastFlushedLSN().asLong();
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

    /**
     * 断线、源库重启等可以重连恢复的错误。先看 SQLSTATE：{@code 08xxx}（连接异常，驱动的 I/O 错误也是 08006）、
     * {@code 57P01}/{@code 57P02}（管理员/崩溃关闭）、{@code 57P03}（"the database system is starting up /
     * shutting down / in recovery mode"：重启窗口里重连会碰到）、{@code 53300}（连接数满）；再看是否由 I/O 异常引起；
     * 最后才按消息文本（旧逻辑，兜底）。
     */
    static boolean isConnectionFailure(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof SQLException sql && sql.getSQLState() != null) {
                String state = sql.getSQLState();
                if (state.startsWith("08") || state.equals("57P01") || state.equals("57P02")
                        || state.equals("57P03") || state.equals("53300")) {
                    return true;
                }
            }
            if (current instanceof java.io.IOException) {
                return true;
            }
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
