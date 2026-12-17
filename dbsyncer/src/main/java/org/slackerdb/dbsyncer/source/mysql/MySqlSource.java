package org.slackerdb.dbsyncer.source.mysql;

import com.github.shyiko.mysql.binlog.BinaryLogClient;
import com.github.shyiko.mysql.binlog.GtidSet;
import com.github.shyiko.mysql.binlog.event.DeleteRowsEventData;
import com.github.shyiko.mysql.binlog.event.Event;
import com.github.shyiko.mysql.binlog.event.EventHeader;
import com.github.shyiko.mysql.binlog.event.EventType;
import com.github.shyiko.mysql.binlog.event.FormatDescriptionEventData;
import com.github.shyiko.mysql.binlog.event.GtidEventData;
import com.github.shyiko.mysql.binlog.event.QueryEventData;
import com.github.shyiko.mysql.binlog.event.RotateEventData;
import com.github.shyiko.mysql.binlog.event.TableMapEventData;
import com.github.shyiko.mysql.binlog.event.UpdateRowsEventData;
import com.github.shyiko.mysql.binlog.event.WriteRowsEventData;
import org.slackerdb.dbsyncer.config.SyncConfig;
import org.slackerdb.dbsyncer.model.ChangeBatch;
import org.slackerdb.dbsyncer.model.ChangeEvent;
import org.slackerdb.dbsyncer.model.SpillableEventList;
import org.slackerdb.dbsyncer.model.SyncPauseException;
import org.slackerdb.dbsyncer.model.TxPosition;
import org.slackerdb.dbsyncer.source.BatchConsumer;
import org.slackerdb.dbsyncer.source.DdlExecutor;
import org.slackerdb.dbsyncer.source.FlushHandler;
import org.slackerdb.dbsyncer.source.SnapshotTableConsumer;
import org.slackerdb.dbsyncer.source.SourceConnections;
import org.slackerdb.dbsyncer.model.SourceTable;
import org.slackerdb.dbsyncer.source.TableMappingRef;
import org.slackerdb.dbsyncer.source.TableSnapshotReader;
import org.slackerdb.dbsyncer.model.TableMapping;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.Serializable;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * MySQL binlog 源：ROW 格式、file+position 位点、快照 + 增量。
 */
public final class MySqlSource {

    private static final Pattern BLOCK_COMMENT = Pattern.compile("(?s)/\\*.*?\\*/");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    /** 连接保持这么久才算"恢复"，重连计数清零。 */
    private static final long STABLE_CONNECTION_MS = 60_000;

    private final SyncConfig.ConnectionConfig connectionConfig;
    private final SyncConfig.JobConfig job;
    private final SyncConfig.ReconnectConfig reconnect;
    private final FlushHandler beforeReconnect;
    private final DdlExecutor ddlExecutor;
    private final List<TableMapping> mappings;
    private final MySqlDdlApplier ddlApplier;
    private final Consumer<String> ddlFailure;
    private final Logger logger;
    private final Endpoint endpoint;

    private volatile boolean stopped;
    private volatile BinaryLogClient client;
    private volatile String currentFile;
    private volatile long currentPosition;
    private volatile RuntimeException failure;
    private volatile long connectedAt;
    /** prepare() 时读到的源库身份与 GTID 模式。 */
    private volatile String serverUuid;
    private volatile boolean gtidEnabled;
    /** GTID 续传时：已交给 consumer 的事务集合；null 表示按 file/position。只在事件线程上修改。 */
    private GtidSet appliedGtids;
    private String pendingGtid;
    /** 当前事务的源库提交时间（毫秒，来自 GTID 事件）与最近事件头时间；只在事件线程上修改。 */
    private long pendingCommitTime;
    private long headerTime;
    private long lastPositionOnlyAt;
    /** 有无关事务的位点因限流还没交出去。 */
    private boolean positionOnlyPending;
    private volatile long lastReadSourceTime;
    private volatile boolean caughtUp;
    private static final long HEARTBEAT_INTERVAL_MS = 5_000;
    private static final long POSITION_ONLY_INTERVAL_MS = 1_000;
    private static final long LOCK_RETRY_INTERVAL_MS = 5_000;
    private static final int ER_LOCK_WAIT_TIMEOUT = 1205;
    /** 处理过的事务数（含与本作业无关的事务），用于判断一次连接是否有进展。 */
    private volatile long committedTransactions;
    private BatchConsumer consumer;

    private final Map<Long, TableMapping> tableMap = new HashMap<>();
    /** 当前事务的行事件；超过 batch.maxBufferedBytes 后溢出到临时文件（大事务），见 SpillableEventList。 */
    private SpillableEventList events;
    private final long transactionSpillBytes;
    private volatile long spilledTransactions;

    /** 溢出到磁盘的大事务个数（本次运行）。 */
    public long spilledTransactions() {
        return spilledTransactions;
    }

    public MySqlSource(SyncConfig.ConnectionConfig connectionConfig, SyncConfig.JobConfig job,
                       List<TableMapping> mappings, SyncConfig.ReconnectConfig reconnect,
                       FlushHandler beforeReconnect, DdlExecutor ddlExecutor,
                       MySqlDdlApplier ddlApplier, Consumer<String> ddlFailure,
                       long transactionSpillBytes, Logger logger) {
        this.transactionSpillBytes = transactionSpillBytes;
        this.events = new SpillableEventList(transactionSpillBytes);
        this.connectionConfig = connectionConfig;
        this.job = job;
        this.mappings = mappings;
        this.reconnect = reconnect;
        this.beforeReconnect = beforeReconnect;
        this.ddlExecutor = ddlExecutor;
        this.ddlApplier = ddlApplier;
        this.ddlFailure = ddlFailure;
        this.logger = logger;
        this.endpoint = Endpoint.parse(connectionConfig.url);
    }

    /** 同一 binlog 文件内的字节差；跨文件无法用字节表达，返回 null。 */
    public Long lagBytes(String file, long position) {
        if (file == null || position <= 0) {
            return null;
        }
        try {
            BinlogStatus current = probePosition();
            if (!file.equals(current.file())) {
                return null;
            }
            return Math.max(0, current.position() - position);
        } catch (Exception e) {
            logger.debug("[DBSYNCER][{}] lag query failed: {}", job.name, e.getMessage());
            return null;
        }
    }

    /**
     * 状态接口用的短超时读取：源库半死时不能让 HTTP 线程挂住。
     * MySQL 驱动的 {@code connectTimeout}/{@code socketTimeout} 单位是毫秒。
     */
    private BinlogStatus probePosition() throws SQLException {
        try (Connection connection = SourceConnections.open(connectionConfig, Map.of(
                "connectTimeout", "3000",
                "socketTimeout", "5000"))) {
            return readPosition(connection);
        }
    }

    /** 校验源库配置并返回当前 binlog 位点。 */
    public Prepared prepare() throws SQLException {
        warnUnlessCursorFetch();
        try (Connection connection = SourceConnections.open(connectionConfig)) {
            validate(connection);
            validateBinlogFilters(connection);
        }
        long serverId = deriveServerId();
        BinlogStatus position;
        try (Connection connection = SourceConnections.open(connectionConfig)) {
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery("SELECT @@server_id, @@server_uuid, @@gtid_mode")) {
                rs.next();
                if (rs.getLong(1) == serverId) {
                    throw new SQLException("derived serverId [" + serverId
                            + "] equals the source @@server_id; choose a different job name");
                }
                this.serverUuid = rs.getString(2);
                this.gtidEnabled = "ON".equalsIgnoreCase(rs.getString(3));
            }
            position = readPosition(connection);
        }
        logger.info("[DBSYNCER][{}] source server_uuid={}, gtid_mode={}", job.name, serverUuid,
                gtidEnabled ? "ON" : "OFF");
        return new Prepared(position(position));
    }

    /** 当前源库上的一个位点：开了 GTID 时带上 GTID 集合。 */
    private TxPosition position(BinlogStatus status) {
        return TxPosition.mysql(status.file(), status.position(),
                gtidEnabled ? status.executedGtidSet() : null, serverUuid);
    }

    /**
     * 检查检查点能否在当前源库上续传，返回实际续传用的位点。必须在 {@link #prepare()} 之后调用。
     *
     * <p>不能续传时直接失败并说明原因（需要 resync），而不是连上后报 1236、或者更糟——按 file/position
     * 在另一台源库上"续传"到一个不相干的位置：</p>
     * <ul>
     *   <li>GTID：源库已清理（{@code gtid_purged}）作业还没应用的事务；或者检查点里有源库没有的事务
     *       （切到了落后的实例）；</li>
     *   <li>file/position：源库换了（{@code server_uuid} 不同）；或者检查点所在的 binlog 文件已被清理。</li>
     * </ul>
     */
    public TxPosition resume(TxPosition checkpoint) throws SQLException {
        try (Connection connection = SourceConnections.open(connectionConfig)) {
            if (checkpoint.gtidSet != null) {
                if (gtidEnabled) {
                    GtidSet applied = gtidSet(checkpoint.gtidSet);
                    GtidSet purged = gtidSet(stringVariable(connection, "SELECT @@GLOBAL.gtid_purged"));
                    if (!purged.isContainedWithin(applied)) {
                        throw new SQLException("the source has purged binlog transactions this job has not"
                                + " applied yet (gtid_purged=" + purged + ", checkpoint=" + applied
                                + "); restart the job with resync=true");
                    }
                    GtidSet executed = gtidSet(readPosition(connection).executedGtidSet());
                    if (!applied.isContainedWithin(executed)) {
                        throw new SQLException("the checkpoint contains transactions this source does not have"
                                + " (checkpoint=" + applied + ", source gtid_executed=" + executed + ");"
                                + " the source is behind or diverged; point the job at an up-to-date source"
                                + " or restart it with resync=true");
                    }
                    logger.info("[DBSYNCER][{}] resuming by GTID set {}", job.name, applied);
                    return TxPosition.mysql(checkpoint.binlogFile, checkpoint.binlogPosition, applied.toString(),
                            serverUuid);
                }
                logger.warn("[DBSYNCER][{}] the checkpoint has a GTID set but the source has gtid_mode=OFF;"
                        + " resuming by file/position", job.name);
                checkpoint = checkpoint.withoutGtid();
            }
            if (checkpoint.serverUuid != null && serverUuid != null && !checkpoint.serverUuid.equals(serverUuid)) {
                throw new SQLException("the source server changed (server_uuid " + checkpoint.serverUuid + " -> "
                        + serverUuid + "); a binlog file/position checkpoint is only valid on the server that"
                        + " wrote it. Restart the job with resync=true (enable GTID on the source to survive"
                        + " failovers)");
            }
            if (!binlogFiles(connection).contains(checkpoint.binlogFile)) {
                throw new SQLException("binlog file [" + checkpoint.binlogFile + "] of the checkpoint is no longer"
                        + " on the source (purged); restart the job with resync=true");
            }
            if (gtidEnabled) {
                logger.info("[DBSYNCER][{}] the source has GTID enabled but this checkpoint has no GTID set;"
                        + " resuming by file/position (restart once with resync=true to switch to GTID)", job.name);
            }
            return TxPosition.mysql(checkpoint.binlogFile, checkpoint.binlogPosition, null, serverUuid);
        }
    }

    private static List<String> binlogFiles(Connection connection) throws SQLException {
        List<String> files = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SHOW BINARY LOGS")) {
            while (rs.next()) {
                files.add(rs.getString(1));
            }
        }
        return files;
    }

    private static String stringVariable(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    /** {@code @@gtid_executed} 等的文本里有换行：去掉空白后解析。 */
    static GtidSet gtidSet(String text) {
        return new GtidSet(text == null ? "" : WHITESPACE.matcher(text).replaceAll(""));
    }

    private void validate(Connection connection) throws SQLException {
        String logBin = variable(connection, "log_bin");
        if (!"ON".equalsIgnoreCase(logBin) && !"1".equals(logBin)) {
            throw new SQLException("log_bin must be ON");
        }
        String format = variable(connection, "binlog_format");
        if (!"ROW".equalsIgnoreCase(format)) {
            throw new SQLException("binlog_format must be ROW, got " + format);
        }
        String rowImage = variable(connection, "binlog_row_image");
        if (!"FULL".equalsIgnoreCase(rowImage)) {
            throw new SQLException("binlog_row_image must be FULL, got " + rowImage);
        }
        // 压缩事务会包在 TRANSACTION_PAYLOAD 里，行事件的位点语义与普通事件不同，当前不支持。
        String compression = variable(connection, "binlog_transaction_compression");
        if ("ON".equalsIgnoreCase(compression) || "1".equals(compression)) {
            throw new SQLException("binlog_transaction_compression must be OFF: compressed transactions"
                    + " are not supported");
        }
        // 部分 JSON 更新会在行事件里放 JSON_DIFF，当前解码器不支持。
        String rowValueOptions = variable(connection, "binlog_row_value_options");
        if (rowValueOptions != null && !rowValueOptions.isBlank()) {
            throw new SQLException("binlog_row_value_options must be empty (found ["
                    + rowValueOptions + "]); partial JSON updates are not supported");
        }
    }

    private static String variable(Connection connection, String name) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SHOW VARIABLES LIKE ?")) {
            statement.setString(1, name);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getString(2) : null;
            }
        }
    }

    /**
     * 没有 {@code useCursorFetch=true} 时 mysql-connector 会把整个结果集读进内存，
     * 大表快照可能直接把服务端打爆。这里只告警（小表仍然能正常工作），把选择权留给用户。
     */
    private void warnUnlessCursorFetch() {
        String url = connectionConfig.url == null ? "" : connectionConfig.url.toLowerCase(Locale.ROOT);
        boolean enabled = url.contains("usecursorfetch=true") || url.contains("usecursorfetch=1");
        if (!enabled) {
            logger.warn("[DBSYNCER][{}] JDBC URL has no useCursorFetch=true; large table snapshots"
                    + " will buffer the whole result set in memory", job.name);
        }
    }

    /**
     * 源端配置了 {@code --binlog-do-db}/{@code --binlog-ignore-db} 时，被同步的库必须在允许范围内，
     * 否则 binlog 里根本没有这些表的行事件（作业会一直 STREAMING 但什么都不同步）。
     */
    private void validateBinlogFilters(Connection connection) throws SQLException {
        String[] filters = readBinlogFilters(connection);
        String doDb = filters[0];
        String ignoreDb = filters[1];
        if ((doDb == null || doDb.isBlank()) && (ignoreDb == null || ignoreDb.isBlank())) {
            return;
        }
        for (String schema : sourceSchemas()) {
            if (doDb != null && !doDb.isBlank() && !listContains(doDb, schema)) {
                throw new SQLException("source filters binlog to [" + doDb + "] but schema ["
                        + schema + "] is not included; the synced databases must be listed in"
                        + " --binlog-do-db");
            }
            if (ignoreDb != null && !ignoreDb.isBlank() && listContains(ignoreDb, schema)) {
                throw new SQLException("source ignores binlog for schema [" + schema
                        + "] (--binlog-ignore-db=" + ignoreDb + "); remove it from the ignore list");
            }
        }
    }

    private java.util.Set<String> sourceSchemas() {
        Set<String> schemas = new LinkedHashSet<>();
        for (TableMapping mapping : mappings) {
            schemas.add(mapping.source().schema);
        }
        return schemas;
    }

    private static boolean listContains(String list, String value) {
        for (String item : list.split(",")) {
            if (item.trim().equalsIgnoreCase(value)) {
                return true;
            }
        }
        return false;
    }

    /** @return {Binlog_Do_DB, Binlog_Ignore_DB}；取不到时返回 null（不因此让作业启动失败）。 */
    private String[] readBinlogFilters(Connection connection) {
        String[] result = new String[]{null, null};
        for (String sql : new String[]{"SHOW BINARY LOG STATUS", "SHOW MASTER STATUS"}) {
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                if (rs.next() && rs.getMetaData().getColumnCount() >= 4) {
                    result[0] = rs.getString(3);
                    result[1] = rs.getString(4);
                }
                return result;
            } catch (SQLException e) {
                // 老版本没有 SHOW BINARY LOG STATUS，继续试 SHOW MASTER STATUS。
            }
        }
        logger.debug("[DBSYNCER][{}] cannot read binlog filters (both status statements failed)", job.name);
        return result;
    }

    /** MySQL 8.4 起 {@code SHOW MASTER STATUS} 改名，按版本降级。 */
    private BinlogStatus readPosition(Connection connection) throws SQLException {
        try {
            return readPosition(connection, "SHOW BINARY LOG STATUS");
        } catch (SQLException first) {
            try {
                return readPosition(connection, "SHOW MASTER STATUS");
            } catch (SQLException second) {
                second.addSuppressed(first);
                throw second;
            }
        }
    }

    private BinlogStatus readPosition(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            if (!rs.next()) {
                throw new SQLException("cannot read binlog position; is binary logging enabled?");
            }
            // 同一条语句给出 file/position 和 Executed_Gtid_Set：两者天然一致。
            return new BinlogStatus(rs.getString("File"), rs.getLong("Position"),
                    gtidSet(rs.getString("Executed_Gtid_Set")).toString());
        }
    }

    /** 阻塞读取 binlog；consumer 成功返回后才推进位点。 */
    public void startWal(TxPosition start, BatchConsumer batchConsumer) throws Exception {
        this.consumer = batchConsumer;
        this.currentFile = start.binlogFile;
        this.currentPosition = start.binlogPosition;
        // GTID 续传：自己维护"已应用"的集合，只在事务边界（交给 consumer 时）加入，重连时按它定位。
        this.appliedGtids = start.gtidSet == null ? null : gtidSet(start.gtidSet);
        int failures = 0;
        while (!stopped && !Thread.currentThread().isInterrupted()) {
            failure = null;
            // 上次连接可能读到半个事务就断了：这些事件既没提交也不能保留，
            // 重连后从 currentPosition 重新读取，所以必须清空，否则同一批行会被应用两次。
            events.clear();
            pendingGtid = null;
            caughtUp = false;
            long committedAtStart = committedTransactions;
            connectedAt = 0;
            try {
                BinaryLogClient current = new BinaryLogClient(endpoint.host(), endpoint.port(),
                        connectionConfig.username,
                        connectionConfig.password == null ? "" : connectionConfig.password);
                current.setServerId(deriveServerId());
                // 源库空闲时按这个周期发心跳：用来判断"已追平"（lag 秒数记 0），也让死连接尽早被发现。
                current.setHeartbeatInterval(HEARTBEAT_INTERVAL_MS);
                if (appliedGtids != null) {
                    current.setGtidSet(appliedGtids.toString());
                } else {
                    current.setBinlogFilename(currentFile);
                    current.setBinlogPosition(currentPosition);
                }
                current.setEventDeserializer(MySqlRowsDeserializers.create());
                current.registerEventListener(this::handleEvent);
                current.registerLifecycleListener(new BinaryLogClient.LifecycleListener() {
                    @Override
                    public void onConnect(BinaryLogClient ignored) {
                        connectedAt = System.currentTimeMillis();
                    }

                    @Override
                    public void onCommunicationFailure(BinaryLogClient ignored, Exception ex) {
                    }

                    @Override
                    public void onEventDeserializationFailure(BinaryLogClient ignored, Exception ex) {
                        logger.error("[DBSYNCER][{}] binlog deserialization failed: {}", job.name,
                                ex.getMessage());
                    }

                    @Override
                    public void onDisconnect(BinaryLogClient ignored) {
                    }
                });
                client = current;
                if (appliedGtids != null) {
                    logger.info("[DBSYNCER][{}] binlog replication started after GTID set {} (serverId={})",
                            job.name, appliedGtids, current.getServerId());
                } else {
                    logger.info("[DBSYNCER][{}] binlog replication started at {}:{} (serverId={})",
                            job.name, currentFile, currentPosition, current.getServerId());
                }
                current.connect();
            } catch (Exception e) {
                if (stopped) {
                    return;
                }
                if (e instanceof SyncPauseException pause) {
                    throw pause;
                }
                // 事件线程捕获的致命错误（DDL 失败、写入失败等）不应被当成可重连故障。
                RuntimeException captured = failure;
                if (captured != null) {
                    throw captured;
                }
                logger.warn("[DBSYNCER][{}] binlog connection issue: {}", job.name, e.getMessage());
            } finally {
                BinaryLogClient current = client;
                client = null;
                if (current != null) {
                    try {
                        current.disconnect();
                    } catch (IOException ignored) {
                    }
                }
            }
            if (stopped) {
                return;
            }
            // 事件回调里出错时（DDL 失败、需要暂停）会记下 failure 并主动断开；BinaryLogClient.connect()
            // 在断开后是正常返回、不抛异常的，所以这里也要检查，否则错误会被当成断线反复重连、最终丢失原因。
            RuntimeException captured = failure;
            if (captured != null) {
                throw captured;
            }
            // 连接确实恢复了才把重连计数清零：推进了位点，或者稳定连接超过 STABLE_CONNECTION_MS
            // （源库空闲时位点不动）。只连上、立刻又断（例如每次都卡在同一个坏事件上）不清零，避免无限重连。
            // 用"处理过的事务数"判断进展：GTID 模式下连接一开始的 ROTATE 就会改变 file/position。
            boolean progressed = committedTransactions != committedAtStart;
            long connected = connectedAt;
            boolean stable = connected > 0 && System.currentTimeMillis() - connected >= STABLE_CONNECTION_MS;
            if (progressed || stable) {
                failures = 0;
            }
            failures++;
            if (failures > reconnect.maxAttempts) {
                throw new SQLException("MySQL binlog replication failed after " + failures + " attempts");
            }
            logger.warn("[DBSYNCER][{}] binlog disconnected, reconnect {}/{} in {} ms",
                    job.name, failures, reconnect.maxAttempts, reconnect.intervalMs);
            if (!sleep(reconnect.intervalMs)) {
                return;
            }
            beforeReconnect.flush();
        }
    }

    private synchronized void handleEvent(Event event) {
        if (stopped || consumer == null) {
            return;
        }
        EventHeader header = event.getHeader();
        EventType type = header.getEventType();
        long nextPosition = header instanceof com.github.shyiko.mysql.binlog.event.EventHeaderV4 v4
                ? v4.getNextPosition()
                : currentPosition;
        // 没有 GTID 事件（gtid_mode=OFF）时，用事务里事件头的时间（语句开始时间，秒精度）。
        if (type != EventType.HEARTBEAT && type != EventType.ROTATE && type != EventType.FORMAT_DESCRIPTION
                && header.getTimestamp() > 0) {
            headerTime = header.getTimestamp();
        }
        try {
            switch (type) {
                case TABLE_MAP -> handleTableMap(event.getData());
                case EXT_WRITE_ROWS, PRE_GA_WRITE_ROWS, WRITE_ROWS -> handleWriteRows(event.getData());
                case EXT_UPDATE_ROWS, PRE_GA_UPDATE_ROWS, UPDATE_ROWS -> handleUpdateRows(event.getData());
                case EXT_DELETE_ROWS, PRE_GA_DELETE_ROWS, DELETE_ROWS -> handleDeleteRows(event.getData());
                case QUERY -> handleQuery(event.getData(), nextPosition);
                case TRANSACTION_PAYLOAD -> throw new SyncPauseException(
                        "compressed transaction (binlog_transaction_compression=ON) is not supported;"
                                + " set binlog_transaction_compression=OFF and restart the job");
                case GTID -> {
                    // 新事务开始，说明上一个事务已经结束：没有 XID/COMMIT 的语句（GRANT、ANALYZE ...）
                    // 也要算作已处理，否则 GTID 集合会出现空洞。
                    commitPendingGtid();
                    caughtUp = false;
                    pendingCommitTime = 0;
                    if (event.getData() instanceof GtidEventData data) {
                        pendingGtid = data.getMySqlGtid() != null ? data.getMySqlGtid().toString() : data.getGtid();
                        pendingCommitTime = commitTime(data);
                    }
                }
                case HEARTBEAT -> {
                    caughtUp = true;
                    // 源库空闲了：把限流时没交出去的无关事务位点补交，空闲期间的检查点就是最新的。
                    if (positionOnlyPending && events.isEmpty() && pendingGtid == null) {
                        positionOnlyPending = false;
                        lastPositionOnlyAt = System.currentTimeMillis();
                        consumer.accept(new ChangeBatch(List.of(), positionAfterTransaction(currentPosition),
                                lastReadSourceTime));
                    }
                }
                case XID -> {
                    flush(nextPosition);
                    logger.debug("[DBSYNCER][{}] commit xid event at {}", job.name, nextPosition);
                }
                case ROTATE -> {
                    RotateEventData data = event.getData();
                    currentFile = data.getBinlogFilename();
                    currentPosition = data.getBinlogPosition();
                }
                case FORMAT_DESCRIPTION -> {
                    FormatDescriptionEventData data = event.getData();
                    // 重连后 table id 会重新分配，旧的映射不能复用。
                    tableMap.clear();
                    logger.debug("[DBSYNCER][{}] binlog format version {}", job.name, data.getBinlogVersion());
                }
                default -> {
                    // HEARTBEAT/GTID/etc.
                }
            }
        } catch (Exception e) {
            if (stopped || e instanceof InterruptedException) {
                // 停止途中回调抛出的中断不是故障：交给连接循环看到 stopped 后退出。
                disconnectQuietly();
                return;
            }
            failure = e instanceof SyncPauseException pause ? pause
                    : new RuntimeException("binlog event " + type + " failed: " + e.getMessage(), e);
            disconnectQuietly();
        }
    }

    private void disconnectQuietly() {
        BinaryLogClient current = client;
        if (current == null) {
            return;
        }
        try {
            current.disconnect();
        } catch (IOException ignored) {
        }
    }

    private void handleTableMap(TableMapEventData data) {
        TableMapping mapping = mapping((data.getDatabase() + "." + data.getTable())
                .toLowerCase(Locale.ROOT));
        if (mapping != null) {
            tableMap.put(data.getTableId(), mapping);
        } else {
            tableMap.remove(data.getTableId());
        }
    }

    private TableMapping mapping(String key) {
        for (TableMapping mapping : mappings) {
            if (mapping.sourceKey().equals(key)) {
                return mapping;
            }
        }
        return null;
    }

    private void handleWriteRows(WriteRowsEventData data) {
        TableMapping mapping = tableMap.get(data.getTableId());
        if (mapping == null) {
            return;
        }
        for (Object[] row : data.getRows()) {
            events.add(ChangeEvent.insert(mapping.source().schema, mapping.source().table,
                    rowToMap(mapping, row, data.getIncludedColumns()), System.currentTimeMillis()));
        }
    }

    private void handleUpdateRows(UpdateRowsEventData data) {
        TableMapping mapping = tableMap.get(data.getTableId());
        if (mapping == null) {
            return;
        }
        BitSet beforeColumns = data.getIncludedColumnsBeforeUpdate();
        BitSet afterColumns = data.getIncludedColumns();
        for (Map.Entry<Serializable[], Serializable[]> row : data.getRows()) {
            Map<String, Object> before = rowToMap(mapping, row.getKey(), beforeColumns);
            Map<String, Object> after = rowToMap(mapping, row.getValue(), afterColumns);
            Set<String> missing = new LinkedHashSet<>();
            for (SourceTable.SourceColumn column : mapping.source().columns) {
                if (!after.containsKey(column.name)) {
                    missing.add(column.name);
                }
            }
            events.add(ChangeEvent.update(mapping.source().schema, mapping.source().table, before, after,
                    missing, System.currentTimeMillis()));
        }
    }

    private void handleDeleteRows(DeleteRowsEventData data) {
        TableMapping mapping = tableMap.get(data.getTableId());
        if (mapping == null) {
            return;
        }
        for (Object[] row : data.getRows()) {
            events.add(ChangeEvent.delete(mapping.source().schema, mapping.source().table,
                    rowToMap(mapping, row, data.getIncludedColumns()), System.currentTimeMillis()));
        }
    }

    private Map<String, Object> rowToMap(TableMapping mapping, Object[] row, BitSet included) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (included == null) {
            return result;
        }
        int i = included.nextSetBit(0);
        while (i >= 0) {
            if (i < mapping.source().columns.size() && i < row.length) {
                SourceTable.SourceColumn column = mapping.source().columns.get(i);
                result.put(column.name, MySqlValueDecoder.decode(column, row[i]));
            }
            i = included.nextSetBit(i + 1);
        }
        return result;
    }

    private void handleQuery(QueryEventData data, long nextPosition) throws Exception {
        String sql = data.getSql();
        if (sql == null) {
            return;
        }
        if (isCommit(sql)) {
            // 非事务表（MyISAM 等）没有 XID 事件，事务边界只体现为 COMMIT 语句；
            // 不在这里 flush，事件会一直积压到下一次 DDL 或重连。
            flush(nextPosition);
            return;
        }
        if (!isDdl(sql)) {
            return;
        }
        try {
            // DDL 期间独占目标写入：先提交 DDL 之前的行事件，再在同一事务里提交 DDL 与位点。
            TxPosition ddlPosition = positionAfterTransaction(nextPosition);
            ddlExecutor.applyDdl(() -> ddlApplier.applyAtomically(data.getDatabase(), sql, job.name,
                    ddlPosition));
            transactionRead();
            positionOnlyPending = false;
            commitPendingGtid();
            committedTransactions++;
            currentPosition = nextPosition;
            logger.info("[DBSYNCER][{}] DDL applied and checkpoint advanced: {}", job.name, sql);
        } catch (InterruptedException e) {
            // 作业正在停止：不是 DDL 失败。
            Thread.currentThread().interrupt();
            throw e;
        } catch (SyncPauseException e) {
            // 前置 flush 已经判定要暂停（写入失败等），不要改写成"DDL apply failed"。
            // 真正由 DDL 翻译失败抛出的异常不会走到这里。
            throw e;
        } catch (Exception e) {
            if (ddlFailure != null) {
                ddlFailure.accept(sql);
            }
            logger.error("[DBSYNCER][{}] DDL apply failed: {} -- {}", job.name, sql, e.getMessage());
            throw new SyncPauseException("DDL apply failed at " + currentFile + ":" + nextPosition
                    + " (" + e.getMessage() + "); fix the target schema and restart the job");
        }
    }

    private static boolean isCommit(String sql) {
        String lower = BLOCK_COMMENT.matcher(sql).replaceAll(" ");
        lower = WHITESPACE.matcher(lower).replaceAll(" ").trim().toLowerCase(Locale.ROOT);
        while (lower.endsWith(";")) {
            lower = lower.substring(0, lower.length() - 1).trim();
        }
        return switch (lower) {
            case "commit", "commit work", "commit and chain", "commit and no chain", "commit release" -> true;
            default -> false;
        };
    }

    private static boolean isDdl(String sql) {
        String lower = sql.trim().toLowerCase(Locale.ROOT);
        return lower.startsWith("alter ") || lower.startsWith("create ") || lower.startsWith("drop ")
                || lower.startsWith("truncate ") || lower.startsWith("rename ");
    }

    private void flush(long nextPosition) throws Exception {
        long sourceTime = transactionRead();
        if (events.isEmpty()) {
            // 与本作业无关的事务：也要让检查点前进（G1）。逐个事务交出去代价太高（每次都要复制 GTID 集合），
            // 限流到每秒一次；漏掉的最后几个无关事务重启时重放，没有副作用。
            long now = System.currentTimeMillis();
            if (now - lastPositionOnlyAt >= POSITION_ONLY_INTERVAL_MS) {
                lastPositionOnlyAt = now;
                positionOnlyPending = false;
                consumer.accept(new ChangeBatch(List.of(), positionAfterTransaction(nextPosition), sourceTime));
            } else {
                positionOnlyPending = true;
            }
            commitPendingGtid();
            committedTransactions++;
            currentPosition = nextPosition;
            return;
        }
        // 整个事务交出去（不复制：大事务已经溢出到磁盘，复制会把它读回内存）。
        SpillableEventList batchEvents = events;
        events = new SpillableEventList(transactionSpillBytes);
        if (batchEvents.spilled()) {
            spilledTransactions++;
            logger.info("[DBSYNCER][{}] large transaction ({} row events) was spilled to disk", job.name,
                    batchEvents.size());
        }
        positionOnlyPending = false;
        consumer.accept(new ChangeBatch(batchEvents, positionAfterTransaction(nextPosition), sourceTime));
        commitPendingGtid();
        committedTransactions++;
        currentPosition = nextPosition;
    }

    /** 一个事务读完：记下它的源库提交时间（lag 秒数用），返回该时间。 */
    private long transactionRead() {
        long time = pendingCommitTime > 0 ? pendingCommitTime : headerTime;
        pendingCommitTime = 0;
        if (time > 0) {
            lastReadSourceTime = time;
        }
        return time;
    }

    /** GTID 事件里的提交时间（微秒）：优先用最初那台源库的提交时间，经从库复制时也反映真实写入时间。 */
    private static long commitTime(GtidEventData data) {
        long micros = data.getOriginalCommitTimestamp() > 0 ? data.getOriginalCommitTimestamp()
                : data.getImmediateCommitTimestamp();
        return micros > 0 ? micros / 1000 : 0;
    }

    /** 最近读到的事务在源库的提交时间（epoch 毫秒）；0 表示还没读到。 */
    public long lastReadSourceTime() {
        return lastReadSourceTime;
    }

    /** 读取端是否已追平源库：最近收到的是心跳，之后没有新事务。 */
    public boolean caughtUp() {
        return caughtUp;
    }

    /** 当前事务结束后的位点：GTID 集合里包含当前事务（但不修改已应用集合，交给 consumer 成功后才提交）。 */
    private TxPosition positionAfterTransaction(long nextPosition) {
        String gtids = null;
        if (appliedGtids != null) {
            GtidSet next = gtidSet(appliedGtids.toString());
            if (pendingGtid != null) {
                next.add(pendingGtid);
            }
            gtids = next.toString();
        }
        return TxPosition.mysql(currentFile, nextPosition, gtids, serverUuid);
    }

    private void commitPendingGtid() {
        if (appliedGtids != null && pendingGtid != null) {
            appliedGtids.add(pendingGtid);
        }
        pendingGtid = null;
    }

    public void stop() {
        stopped = true;
        disconnectQuietly();
        synchronized (this) {
            // 读到一半的大事务：删掉它的临时文件。
            events.clear();
        }
    }

    /** resync：所有表在同一个 REPEATABLE READ + CONSISTENT SNAPSHOT 事务内读取。 */
    public TxPosition snapshotAll(SyncConfig.SnapshotConfig snapshot, SnapshotTableConsumer consumer)
            throws Exception {
        try (Connection connection = SourceConnections.open(connectionConfig)) {
            // 关掉 autocommit：整段快照都在同一个显式事务里，最后 rollback 结束（快照只读）。
            connection.setAutoCommit(false);
            // 与 mysqldump --single-transaction --master-data 相同的顺序：
            //   全局读锁 → 开一致性快照 → 读 binlog 位点 → 解锁。
            // 如果先开快照再读位点，两条语句之间提交的事务既不在快照里、又早于位点，
            // CDC 会永久跳过它们（静默漏数据）。
            // TIMESTAMP 的文本按会话时区给出：固定为 UTC，见 MySqlValueDecoder。
            try (Statement statement = connection.createStatement()) {
                statement.execute("SET time_zone = '+00:00'");
            }
            lockForConsistentSnapshot(connection, snapshot);
            BinlogStatus snapshotPos;
            try {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ");
                    statement.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT");
                }
                snapshotPos = readPosition(connection);
            } finally {
                unlockTables(connection);
            }
            try {
                TxPosition snapshotPosition = position(snapshotPos);
                for (TableMapping mapping : mappings) {
                    TableMappingRef table = ref(mapping);
                    consumer.begin(table);
                    long total = TableSnapshotReader.read(connection, table, snapshotSql(mapping),
                            snapshot.fetchSize,
                            (label, value) -> MySqlValueDecoder.fromSnapshot(
                                    mapping.source().column(label), value),
                            consumer::rows);
                    consumer.end(table, total);
                    logger.info("[DBSYNCER][{}] snapshot table {} completed, rows={}", job.name,
                            mapping.source().qualifiedName(), total);
                }
                connection.rollback();
                return snapshotPosition;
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
     * 取全局读锁，保证"一致性快照点"和"binlog 位点"之间没有事务提交。
     * 需要 {@code RELOAD} 权限；没有权限时给出可操作的报错，而不是退回有漏数据风险的旧顺序。
     */
    private void lockForConsistentSnapshot(Connection connection, SyncConfig.SnapshotConfig snapshot)
            throws SQLException, InterruptedException {
        // FTWRL 要等正在执行的语句结束；等待期间（以及它超时放弃之后、长语句结束之前）源库上
        // 这些表的新写入都会被堵住。所以：先看有没有长语句，有就不加锁；加锁本身用 lock_wait_timeout 限时。
        try (Statement statement = connection.createStatement()) {
            statement.execute("SET SESSION lock_wait_timeout = " + snapshot.lockWaitTimeoutSeconds);
        }
        boolean guard = snapshot.longQueryGuardSeconds > 0 && canSeeAllThreads(connection);
        String reason = null;
        for (int attempt = 1; attempt <= snapshot.lockAttempts; attempt++) {
            if (attempt > 1 && !sleep(LOCK_RETRY_INTERVAL_MS)) {
                throw new InterruptedException("stopped");
            }
            if (guard) {
                List<String> longQueries = longQueries(connection, snapshot.longQueryGuardSeconds);
                if (!longQueries.isEmpty()) {
                    reason = "statements running for " + snapshot.longQueryGuardSeconds + "s or longer on the"
                            + " source would make FLUSH TABLES WITH READ LOCK block its writes: "
                            + String.join("; ", longQueries);
                    logger.warn("[DBSYNCER][{}] snapshot lock attempt {}/{} postponed: {}", job.name, attempt,
                            snapshot.lockAttempts, reason);
                    continue;
                }
            }
            try (Statement statement = connection.createStatement()) {
                statement.execute("FLUSH TABLES WITH READ LOCK");
                return;
            } catch (SQLException e) {
                if (e.getErrorCode() != ER_LOCK_WAIT_TIMEOUT) {
                    throw new SQLException("cannot start a consistent snapshot: FLUSH TABLES WITH READ LOCK failed ("
                            + e.getMessage() + "); the sync account needs the RELOAD privilege", e);
                }
                reason = "FLUSH TABLES WITH READ LOCK timed out after " + snapshot.lockWaitTimeoutSeconds
                        + "s (snapshot.lockWaitTimeoutSeconds)";
                logger.warn("[DBSYNCER][{}] snapshot lock attempt {}/{} failed: {}", job.name, attempt,
                        snapshot.lockAttempts, reason);
            }
        }
        throw new SQLException("cannot start a consistent snapshot after " + snapshot.lockAttempts
                + " attempt(s): " + reason + "; retry when the source is quieter or tune snapshot.lockAttempts /"
                + " longQueryGuardSeconds / lockWaitTimeoutSeconds");
    }

    /** 没有 PROCESS 权限时只能看到自己的线程，长语句检查无效：记一次 WARN，退回只靠 lock_wait_timeout。 */
    private boolean canSeeAllThreads(Connection connection) {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM information_schema.user_privileges"
                     + " WHERE privilege_type = 'PROCESS' AND grantee = CONCAT(QUOTE(SUBSTRING_INDEX(CURRENT_USER(),"
                     + " '@', 1)), '@', QUOTE(SUBSTRING_INDEX(CURRENT_USER(), '@', -1)))")) {
            if (rs.next() && rs.getInt(1) > 0) {
                return true;
            }
        } catch (SQLException e) {
            logger.debug("[DBSYNCER][{}] cannot check the PROCESS privilege: {}", job.name, e.getMessage());
        }
        logger.warn("[DBSYNCER][{}] the sync account has no PROCESS privilege: cannot check for long-running"
                + " statements before FLUSH TABLES WITH READ LOCK (only lock_wait_timeout applies)", job.name);
        return false;
    }

    private static List<String> longQueries(Connection connection, int seconds) throws SQLException {
        List<String> result = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("SELECT id, user, time, LEFT(info, 80)"
                + " FROM performance_schema.processlist WHERE command NOT IN ('Sleep', 'Daemon', 'Binlog Dump',"
                + " 'Binlog Dump GTID', 'Connect') AND info IS NOT NULL AND time >= ? AND id <> CONNECTION_ID()"
                + " ORDER BY time DESC LIMIT 5")) {
            statement.setInt(1, seconds);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    result.add("id=" + rs.getLong(1) + " user=" + rs.getString(2) + " " + rs.getLong(3) + "s ["
                            + rs.getString(4) + "]");
                }
            }
        }
        return result;
    }

    private void unlockTables(Connection connection) {
        try (Statement statement = connection.createStatement()) {
            statement.execute("UNLOCK TABLES");
        } catch (SQLException e) {
            logger.warn("[DBSYNCER][{}] cannot release the snapshot read lock: {}", job.name, e.getMessage());
        }
    }

    /** 快照查询：日期时间、TIME、YEAR、TINYINT 让 MySQL 自己给出文本/整数，见 {@link MySqlValueDecoder}。 */
    static String snapshotSql(TableMapping mapping) {
        StringBuilder sql = new StringBuilder("SELECT ");
        List<SourceTable.SourceColumn> columns = mapping.source().columns;
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            SourceTable.SourceColumn column = columns.get(i);
            sql.append(MySqlValueDecoder.snapshotExpression(column, quote(column.name)));
        }
        return sql.append(" FROM ").append(quote(mapping.source().schema)).append('.')
                .append(quote(mapping.source().table)).toString();
    }

    private static TableMappingRef ref(TableMapping mapping) {
        return new TableMappingRef(mapping.source().schema, mapping.source().table);
    }

    private long deriveServerId() {
        // 把连接串也算进散列：不同服务器/库上同名作业不会再共用一个 server-id。
        // range 100_000..900_100_000 落在 MySQL 的 unsigned 32-bit 范围内。
        String key = connectionConfig.url + "|" + job.name;
        long hash = key.hashCode() & 0xFFFFFFFFL;
        return 100_000L + (hash % 900_000_000L);
    }

    private static String quote(String identifier) {
        return "`" + identifier.replace("`", "``") + "`";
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

    /** 当前 binlog 位点。 */
    public record Prepared(TxPosition position) {
    }

    /** {@code SHOW BINARY LOG STATUS} 的一行。 */
    private record BinlogStatus(String file, long position, String executedGtidSet) {
    }

    /** JDBC URL 里的 host/port；多主机取第一个，兼容 IPv6 与查询参数。 */
    record Endpoint(String host, int port) {

        private static final int DEFAULT_PORT = 3306;

        static Endpoint parse(String url) {
            String rest = url == null ? "" : url.trim();
            int scheme = rest.indexOf("//");
            if (scheme >= 0) {
                rest = rest.substring(scheme + 2);
            }
            int end = rest.length();
            for (int i = 0; i < rest.length(); i++) {
                char c = rest.charAt(i);
                if (c == '/' || c == '?' || c == ';') {
                    end = i;
                    break;
                }
            }
            String authority = rest.substring(0, end);
            int at = authority.lastIndexOf('@');
            if (at >= 0) {
                authority = authority.substring(at + 1);
            }
            int comma = authority.indexOf(',');
            if (comma >= 0) {
                authority = authority.substring(0, comma);
            }
            if (authority.startsWith("[")) {
                int close = authority.indexOf(']');
                if (close > 0) {
                    String host = authority.substring(1, close);
                    int port = close + 1 < authority.length() && authority.charAt(close + 1) == ':'
                            ? parsePort(authority.substring(close + 2))
                            : DEFAULT_PORT;
                    return new Endpoint(host, port);
                }
                return new Endpoint(authority, DEFAULT_PORT);
            }
            int colon = authority.lastIndexOf(':');
            if (colon < 0) {
                return new Endpoint(authority, DEFAULT_PORT);
            }
            return new Endpoint(authority.substring(0, colon), parsePort(authority.substring(colon + 1)));
        }

        private static int parsePort(String value) {
            try {
                int port = Integer.parseInt(value.trim());
                return port > 0 && port <= 65535 ? port : DEFAULT_PORT;
            } catch (NumberFormatException e) {
                return DEFAULT_PORT;
            }
        }
    }
}
