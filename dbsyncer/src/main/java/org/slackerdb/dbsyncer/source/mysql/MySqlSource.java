package org.slackerdb.dbsyncer.source.mysql;

import com.github.shyiko.mysql.binlog.BinaryLogClient;
import com.github.shyiko.mysql.binlog.event.DeleteRowsEventData;
import com.github.shyiko.mysql.binlog.event.Event;
import com.github.shyiko.mysql.binlog.event.EventHeader;
import com.github.shyiko.mysql.binlog.event.EventType;
import com.github.shyiko.mysql.binlog.event.FormatDescriptionEventData;
import com.github.shyiko.mysql.binlog.event.QueryEventData;
import com.github.shyiko.mysql.binlog.event.RotateEventData;
import com.github.shyiko.mysql.binlog.event.TableMapEventData;
import com.github.shyiko.mysql.binlog.event.UpdateRowsEventData;
import com.github.shyiko.mysql.binlog.event.WriteRowsEventData;
import com.github.shyiko.mysql.binlog.event.XidEventData;
import com.github.shyiko.mysql.binlog.event.deserialization.EventDeserializer;
import org.slackerdb.dbsyncer.config.SyncConfig;
import org.slackerdb.dbsyncer.engine.ChangeBatch;
import org.slackerdb.dbsyncer.engine.ChangeEvent;
import org.slackerdb.dbsyncer.engine.SyncPauseException;
import org.slackerdb.dbsyncer.engine.TxPosition;
import org.slackerdb.dbsyncer.source.BatchConsumer;
import org.slackerdb.dbsyncer.source.SnapshotConsumer;
import org.slackerdb.dbsyncer.source.FlushHandler;
import org.slackerdb.dbsyncer.source.SnapshotTableConsumer;
import org.slackerdb.dbsyncer.source.SourceConnections;
import org.slackerdb.dbsyncer.source.SourceTable;
import org.slackerdb.dbsyncer.source.TableMappingRef;
import org.slackerdb.dbsyncer.target.TableMapping;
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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * MySQL binlog 源：ROW 格式、file+position 位点、快照 + 增量。
 */
public final class MySqlSource {

    private final SyncConfig.ConnectionConfig connectionConfig;
    private final SyncConfig.JobConfig job;
    private final SyncConfig.ReconnectConfig reconnect;
    private final FlushHandler beforeReconnect;
    private final FlushHandler beforeDdl;
    private final List<TableMapping> mappings;
    private final MySqlDdlApplier ddlApplier;
    private final java.util.function.Consumer<String> ddlFailure;
    private final Logger logger;

    private volatile boolean stopped;
    private volatile BinaryLogClient client;
    private volatile String currentFile;
    private volatile long currentPosition;
    private volatile boolean connected;
    private volatile RuntimeException failure;
    private BatchConsumer consumer;

    private final Map<Long, TableMapping> tableMap = new HashMap<>();
    private final List<ChangeEvent> events = new ArrayList<>();
    private final java.util.Set<String> noPkWarned = new java.util.HashSet<>();

    public MySqlSource(SyncConfig.ConnectionConfig connectionConfig, SyncConfig.JobConfig job,
                       List<TableMapping> mappings, SyncConfig.ReconnectConfig reconnect,
                       FlushHandler beforeReconnect, FlushHandler beforeDdl,
                       MySqlDdlApplier ddlApplier, java.util.function.Consumer<String> ddlFailure,
                       Logger logger) {
        this.connectionConfig = connectionConfig;
        this.job = job;
        this.mappings = mappings;
        this.reconnect = reconnect;
        this.beforeReconnect = beforeReconnect;
        this.beforeDdl = beforeDdl;
        this.ddlApplier = ddlApplier;
        this.ddlFailure = ddlFailure;
        this.logger = logger;
    }

    /** 同一 binlog 文件内的字节差；跨文件无法用字节表达，返回 null。 */
    public Long lagBytes(String file, long position) {
        if (file == null || position <= 0) {
            return null;
        }
        try {
            String[] current = currentPosition();
            if (!file.equals(current[0])) {
                return null;
            }
            return Math.max(0, Long.parseLong(current[1]) - position);
        } catch (Exception e) {
            logger.debug("[DBSYNCER][{}] lag query failed: {}", job.name, e.getMessage());
            return null;
        }
    }

    public Prepared prepare() throws SQLException {
        try (Connection connection = SourceConnections.open(connectionConfig)) {
            validate(connection);
        }
        String[] position = currentPosition();
        long serverId = deriveServerId();
        try (Connection connection = SourceConnections.open(connectionConfig)) {
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery("SELECT @@server_id")) {
                if (rs.next() && rs.getLong(1) == serverId) {
                    throw new SQLException("derived serverId [" + serverId
                            + "] equals the source @@server_id; choose a different job name");
                }
            }
        }
        return new Prepared(position[0], Long.parseLong(position[1]), serverId);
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
    }

    private static String variable(Connection connection, String name) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SHOW VARIABLES LIKE ?")) {
            statement.setString(1, name);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getString(2) : null;
            }
        }
    }

    private String[] currentPosition() throws SQLException {
        try (Connection connection = SourceConnections.open(connectionConfig)) {
            return readPosition(connection, "SHOW BINARY LOG STATUS");
        } catch (SQLException first) {
            try (Connection connection = SourceConnections.open(connectionConfig)) {
                return readPosition(connection, "SHOW MASTER STATUS");
            } catch (SQLException second) {
                second.addSuppressed(first);
                throw second;
            }
        }
    }

    private String[] readPositionCompat(Connection connection) throws SQLException {
        try {
            return readPosition(connection, "SHOW BINARY LOG STATUS");
        } catch (SQLException first) {
            return readPosition(connection, "SHOW MASTER STATUS");
        }
    }

    private String[] readPosition(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            if (!rs.next()) {
                throw new SQLException("cannot read binlog position; is binary logging enabled?");
            }
            return new String[]{rs.getString("File"), String.valueOf(rs.getLong("Position"))};
        }
    }

    /** 阻塞读取 binlog；consumer 成功返回后才推进位点。 */
    public void startWal(String file, long position, BatchConsumer batchConsumer) throws Exception {
        this.consumer = batchConsumer;
        this.currentFile = file;
        this.currentPosition = position;
        int failures = 0;
        while (!stopped && !Thread.currentThread().isInterrupted()) {
            boolean wasConnected = false;
            try {
                BinaryLogClient current = new BinaryLogClient(host(), port(), connectionConfig.username,
                        connectionConfig.password == null ? "" : connectionConfig.password);
                current.setServerId(deriveServerId());
                current.setBinlogFilename(currentFile);
                current.setBinlogPosition(currentPosition);
                EventDeserializer deserializer = new EventDeserializer();
                deserializer.setCompatibilityMode(EventDeserializer.CompatibilityMode.CHAR_AND_BINARY_AS_BYTE_ARRAY);
                current.setEventDeserializer(deserializer);
                current.registerEventListener(this::handleEvent);
                current.registerLifecycleListener(new BinaryLogClient.LifecycleListener() {
                    @Override
                    public void onConnect(BinaryLogClient ignored) {
                        connected = true;
                    }

                    @Override
                    public void onCommunicationFailure(BinaryLogClient ignored, Exception ex) {
                        connected = false;
                    }

                    @Override
                    public void onEventDeserializationFailure(BinaryLogClient ignored, Exception ex) {
                        logger.error("[DBSYNCER][{}] binlog deserialization failed: {}", job.name, ex.getMessage());
                    }

                    @Override
                    public void onDisconnect(BinaryLogClient ignored) {
                        connected = false;
                    }
                });
                client = current;
                logger.info("[DBSYNCER][{}] binlog replication started at {}:{} (serverId={})",
                        job.name, currentFile, currentPosition, current.getServerId());
                current.connect();
                wasConnected = connected || wasConnected;
            } catch (Exception e) {
                failure = null;
                if (stopped) {
                    return;
                }
                if (e instanceof SyncPauseException pause) {
                    throw pause;
                }
                logFailure(e);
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
            RuntimeException fatal = failure;
            if (fatal != null) {
                throw fatal;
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

    private void logFailure(Exception e) {
        if (e instanceof SyncPauseException) {
            return;
        }
        logger.warn("[DBSYNCER][{}] binlog connection issue: {}", job.name, e.getMessage());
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
        try {
            switch (type) {
                case TABLE_MAP -> handleTableMap(event.getData());
                case EXT_WRITE_ROWS, PRE_GA_WRITE_ROWS, WRITE_ROWS -> handleWriteRows(event.getData());
                case EXT_UPDATE_ROWS, PRE_GA_UPDATE_ROWS, UPDATE_ROWS -> handleUpdateRows(event.getData());
                case EXT_DELETE_ROWS, PRE_GA_DELETE_ROWS, DELETE_ROWS -> handleDeleteRows(event.getData());
                case QUERY -> handleQuery(event.getData(), nextPosition);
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
                    logger.debug("[DBSYNCER][{}] binlog format version {}", job.name, data.getBinlogVersion());
                }
                default -> {
                    // HEARTBEAT/GTID/etc.
                }
            }
        } catch (SyncPauseException pause) {
            failure = pause;
            try {
                if (client != null) {
                    client.disconnect();
                }
            } catch (IOException ignored) {
            }
        } catch (Exception e) {
            failure = new RuntimeException("binlog event " + type + " failed: " + e.getMessage(), e);
            try {
                if (client != null) {
                    client.disconnect();
                }
            } catch (IOException ignored) {
            }
        }
    }

    private void handleTableMap(TableMapEventData data) {
        String key = (data.getDatabase() + "." + data.getTable()).toLowerCase(Locale.ROOT);
        TableMapping mapping = mapping(key);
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

    private boolean skipNoPk(TableMapping mapping, String operation) {
        if (!mapping.source.primaryKey.isEmpty()) {
            return false;
        }
        String key = mapping.sourceKey();
        if (noPkWarned.add(key)) {
            logger.warn("[DBSYNCER][{}] source table {} has no primary key; skip {} events",
                    job.name, mapping.source.qualifiedName(), operation);
        }
        return true;
    }

    private void handleWriteRows(WriteRowsEventData data) {
        TableMapping mapping = tableMap.get(data.getTableId());
        if (mapping == null) {
            return;
        }
        for (Object[] row : data.getRows()) {
            events.add(ChangeEvent.insert(mapping.source.schema, mapping.source.table,
                    rowToMap(mapping, row, data.getIncludedColumns()), System.currentTimeMillis()));
        }
    }

    private void handleUpdateRows(UpdateRowsEventData data) {
        TableMapping mapping = tableMap.get(data.getTableId());
        if (mapping == null || skipNoPk(mapping, "UPDATE")) {
            return;
        }
        BitSet beforeColumns = data.getIncludedColumnsBeforeUpdate();
        BitSet afterColumns = data.getIncludedColumns();
        for (Map.Entry<Serializable[], Serializable[]> row : data.getRows()) {
            Map<String, Object> before = rowToMap(mapping, row.getKey(), beforeColumns);
            Map<String, Object> after = rowToMap(mapping, row.getValue(), afterColumns);
            Set<String> missing = new LinkedHashSet<>();
            for (SourceTable.SourceColumn column : mapping.source.columns) {
                if (!after.containsKey(column.name)) {
                    missing.add(column.name);
                }
            }
            events.add(ChangeEvent.update(mapping.source.schema, mapping.source.table, before, after,
                    missing, System.currentTimeMillis()));
        }
    }

    private void handleDeleteRows(DeleteRowsEventData data) {
        TableMapping mapping = tableMap.get(data.getTableId());
        if (mapping == null || skipNoPk(mapping, "DELETE")) {
            return;
        }
        for (Object[] row : data.getRows()) {
            events.add(ChangeEvent.delete(mapping.source.schema, mapping.source.table,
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
            if (i < mapping.source.columns.size() && i < row.length) {
                SourceTable.SourceColumn column = mapping.source.columns.get(i);
                result.put(column.name, MySqlValueDecoder.decode(column, row[i]));
            }
            i = included.nextSetBit(i + 1);
        }
        return result;
    }

    private void handleQuery(QueryEventData data, long nextPosition) throws Exception {
        String sql = data.getSql();
        if (sql == null || !isDdl(sql)) {
            return;
        }
        try {
            // 先把 DDL 之前的行事件提交并推进检查点，避免 DDL 后旧结构事件写入新表结构。
            beforeDdl.flush();
            ddlApplier.applyAtomically(data.getDatabase(), sql, job.name,
                    TxPosition.mysql(currentFile, nextPosition));
            currentPosition = nextPosition;
            logger.info("[DBSYNCER][{}] DDL applied and checkpoint advanced: {}", job.name, sql);
        } catch (Exception e) {
            if (ddlFailure != null) {
                ddlFailure.accept(sql);
            }
            logger.error("[DBSYNCER][{}] DDL apply failed: {} -- {}", job.name, sql, e.getMessage());
            throw new SyncPauseException("DDL apply failed at " + currentFile + ":" + nextPosition
                    + " (" + e.getMessage() + "); fix the target schema and restart the job");
        }
    }

    private static boolean isDdl(String sql) {
        String lower = sql.trim().toLowerCase(Locale.ROOT);
        return lower.startsWith("alter ") || lower.startsWith("create ") || lower.startsWith("drop ")
                || lower.startsWith("truncate ") || lower.startsWith("rename ");
    }

    private void flush(long nextPosition) throws Exception {
        if (events.isEmpty()) {
            currentPosition = nextPosition;
            return;
        }
        List<ChangeEvent> batchEvents = new ArrayList<>(events);
        events.clear();
        consumer.accept(new ChangeBatch(batchEvents, TxPosition.mysql(currentFile, nextPosition)));
        currentPosition = nextPosition;
    }

    public void stop() {
        stopped = true;
        BinaryLogClient current = client;
        if (current != null) {
            try {
                current.disconnect();
            } catch (IOException ignored) {
            }
        }
    }

    /** resync：所有表在同一个 REPEATABLE READ + CONSISTENT SNAPSHOT 事务内读取。 */
    public TxPosition snapshotAll(SyncConfig.SnapshotConfig snapshot, SnapshotTableConsumer consumer) throws Exception {
        try (Connection connection = SourceConnections.open(connectionConfig)) {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ");
                statement.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT");
            }
            try {
                String[] snapshotPos = readPositionCompat(connection);
                TxPosition snapshotPosition = TxPosition.mysql(snapshotPos[0], Long.parseLong(snapshotPos[1]));
                for (TableMapping mapping : mappings) {
                    consumer.begin(mapping);
                    String table = quote(mapping.source.schema) + "." + quote(mapping.source.table);
                    long total = 0;
                    try (Statement statement = connection.createStatement()) {
                        statement.setFetchSize(Math.max(1, snapshot.fetchSize));
                        try (ResultSet rs = statement.executeQuery("SELECT * FROM " + table)) {
                            List<Map<String, Object>> rows = new ArrayList<>(Math.min(snapshot.fetchSize, 2000));
                            while (rs.next()) {
                                rows.add(readRow(rs));
                                total++;
                                if (rows.size() >= Math.min(snapshot.fetchSize, 2000)) {
                                    consumer.rows(new TableMappingRef(mapping.source.schema, mapping.source.table),
                                            rows, total);
                                    rows = new ArrayList<>(Math.min(snapshot.fetchSize, 2000));
                                }
                            }
                            if (!rows.isEmpty()) {
                                consumer.rows(new TableMappingRef(mapping.source.schema, mapping.source.table),
                                        rows, total);
                            }
                        }
                    }
                    consumer.end(mapping, total);
                    logger.info("[DBSYNCER][{}] snapshot table {} completed, rows={}", job.name,
                            mapping.source.qualifiedName(), total);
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

    public long snapshotTable(TableMapping mapping, SyncConfig.SnapshotConfig snapshot,
                              SnapshotConsumer consumer) throws Exception {
        try (Connection connection = SourceConnections.open(connectionConfig)) {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ");
                statement.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT");
            }
            long total = 0;
            try (Statement statement = connection.createStatement()) {
                statement.setFetchSize(Math.max(1, snapshot.fetchSize));
                String table = quote(mapping.source.schema) + "." + quote(mapping.source.table);
                try (ResultSet rs = statement.executeQuery("SELECT * FROM " + table)) {
                    List<Map<String, Object>> rows = new ArrayList<>(Math.min(snapshot.fetchSize, 2000));
                    while (rs.next()) {
                        rows.add(readRow(rs));
                        total++;
                        if (rows.size() >= Math.min(snapshot.fetchSize, 2000)) {
                            consumer.accept(new TableMappingRef(mapping.source.schema, mapping.source.table),
                                    rows, total);
                            rows = new ArrayList<>(Math.min(snapshot.fetchSize, 2000));
                        }
                    }
                    if (!rows.isEmpty()) {
                        consumer.accept(new TableMappingRef(mapping.source.schema, mapping.source.table),
                                rows, total);
                    }
                }
            } finally {
                connection.rollback();
            }
            logger.info("[DBSYNCER][{}] snapshot table {} completed, rows={}", job.name,
                    mapping.source.qualifiedName(), total);
            return total;
        }
    }

    private Map<String, Object> readRow(ResultSet rs) throws SQLException {
        var metadata = rs.getMetaData();
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 1; i <= metadata.getColumnCount(); i++) {
            Object value = rs.getObject(i);
            if (value instanceof java.sql.Array array) {
                value = array.toString();
            }
            row.put(metadata.getColumnName(i), value);
        }
        return row;
    }

    private long deriveServerId() {
        long value = 100_000L + Math.floorMod(job.name.hashCode(), 1_000_000);
        return value & 0xFFFFFFFFL;
    }

    private String host() {
        String rest = connectionConfig.url.substring("jdbc:mysql://".length());
        int slash = rest.indexOf('/');
        String hostPort = slash < 0 ? rest : rest.substring(0, slash);
        if (hostPort.startsWith("[")) {
            int end = hostPort.indexOf(']');
            return end > 0 ? hostPort.substring(1, end) : hostPort;
        }
        int colon = hostPort.lastIndexOf(':');
        return colon < 0 ? hostPort : hostPort.substring(0, colon);
    }

    private int port() {
        String rest = connectionConfig.url.substring("jdbc:mysql://".length());
        int slash = rest.indexOf('/');
        String hostPort = slash < 0 ? rest : rest.substring(0, slash);
        int colon = hostPort.lastIndexOf(':');
        if (colon < 0 || hostPort.startsWith("[")) {
            return 3306;
        }
        try {
            return Integer.parseInt(hostPort.substring(colon + 1));
        } catch (NumberFormatException e) {
            return 3306;
        }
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

    public record Prepared(String file, long position, long serverId) {
    }
}
