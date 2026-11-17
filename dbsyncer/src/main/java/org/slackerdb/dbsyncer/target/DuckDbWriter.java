package org.slackerdb.dbsyncer.target;

import org.slackerdb.dbsyncer.config.SyncConfig;
import org.slackerdb.dbsyncer.engine.ChangeBatch;
import org.slackerdb.dbsyncer.engine.ChangeEvent;
import org.slackerdb.dbsyncer.engine.TxPosition;
import org.slackerdb.dbsyncer.state.SyncStateStore;
import org.slackerdb.dbsyncer.util.SqlIdentifiers;
import org.slf4j.Logger;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.temporal.Temporal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * DuckDB 写入器：集合式 INSERT / INSERT OR REPLACE / DELETE，全作业共用一个事务连接。
 */
public final class DuckDbWriter {

    private static final int MAX_ROWS_PER_STATEMENT = 1000;
    private static final int MAX_PARAMS_PER_STATEMENT = 32_000;

    private final DuckDbTarget target;
    private final SyncStateStore stateStore;
    private final Logger logger;
    private Connection ddlTransaction;

    public DuckDbWriter(DuckDbTarget target, SyncStateStore stateStore, Logger logger) {
        this.target = target;
        this.stateStore = stateStore;
        this.logger = logger;
    }

    public void addColumn(TableMapping mapping, TargetTable.TargetColumn column) throws SQLException {
        runDdl(() -> {
            Connection connection = target.connection();
            DuckDbDdlGenerator.addColumnIfMissing(connection, mapping.target, column.name, column.duckType);
        });
        logger.info("[DBSYNCER][{}] target column added: {}.{} {}",
                mapping.jobName, mapping.target.table, column.name, column.duckType);
    }

    public void dropColumn(TableMapping mapping, String column) throws SQLException {
        runDdl(() -> {
            try (Statement statement = target.connection().createStatement()) {
                statement.execute("ALTER TABLE " + mapping.target.qualifiedName()
                        + " DROP COLUMN IF EXISTS " + SqlIdentifiers.quote(column));
            }
        });
        logger.info("[DBSYNCER][{}] target column dropped: {}.{}",
                mapping.jobName, mapping.target.table, column);
    }

    public void renameColumn(TableMapping mapping, String oldName, String newName) throws SQLException {
        runDdl(() -> {
            try (Statement statement = target.connection().createStatement()) {
                statement.execute("ALTER TABLE " + mapping.target.qualifiedName()
                        + " RENAME COLUMN " + SqlIdentifiers.quote(oldName)
                        + " TO " + SqlIdentifiers.quote(newName));
            }
        });
        logger.info("[DBSYNCER][{}] target column renamed: {}.{} -> {}",
                mapping.jobName, mapping.target.table, oldName, newName);
    }

    public void alterColumnType(TableMapping mapping, String column, String duckType) throws SQLException {
        runDdl(() -> {
            try (Statement statement = target.connection().createStatement()) {
                statement.execute("ALTER TABLE " + mapping.target.qualifiedName()
                        + " ALTER COLUMN " + SqlIdentifiers.quote(column) + " TYPE " + duckType);
            }
        });
        logger.info("[DBSYNCER][{}] target column type changed: {}.{} {}",
                mapping.jobName, mapping.target.table, column, duckType);
    }

    public void truncateTable(TableMapping mapping) throws SQLException {
        runDdl(() -> DuckDbDdlGenerator.truncate(target.connection(), mapping.target));
    }

    public void dropTable(TableMapping mapping) throws SQLException {
        runDdl(() -> {
            try (Statement statement = target.connection().createStatement()) {
                statement.execute("DROP TABLE IF EXISTS " + mapping.target.qualifiedName());
            }
        });
    }

    public void renameTable(TableMapping mapping, TargetTable newTarget) throws SQLException {
        runDdl(() -> {
            try (Statement statement = target.connection().createStatement()) {
                statement.execute("ALTER TABLE " + mapping.target.qualifiedName()
                        + " RENAME TO " + SqlIdentifiers.quote(newTarget.table));
            }
        });
    }

    public void applyDdlTransaction(String jobName, TxPosition position, DdlAction action) throws SQLException {
        target.run(() -> {
            Connection connection = target.connection();
            boolean previous = connection.getAutoCommit();
            connection.setAutoCommit(false);
            ddlTransaction = connection;
            try {
                action.run();
                stateStore.saveCheckpoint(connection, jobName, position, 0);
                connection.commit();
            } catch (Exception e) {
                try {
                    connection.rollback();
                } catch (SQLException ignored) {
                }
                if (e instanceof SQLException sqlException) {
                    throw sqlException;
                }
                throw new SQLException("DDL transaction failed: " + e.getMessage(), e);
            } finally {
                ddlTransaction = null;
                connection.setAutoCommit(previous);
            }
        });
    }

    private void runDdl(DuckDbTarget.SqlRunnable action) throws SQLException {
        if (ddlTransaction != null) {
            action.run();
        } else {
            target.run(action);
        }
    }

    public void prepare(List<TableMapping> mappings) throws SQLException {
        target.run(() -> {
            Connection connection = target.connection();
            for (TableMapping mapping : mappings) {
                DuckDbDdlGenerator.ensureSchema(connection, mapping.target.catalog, mapping.target.schema);
                DuckDbDdlGenerator.createTable(connection, mapping.target);
            }
        });
    }

    /** resync：在同一事务内删除并重建所有目标表。 */
    public void rebuild(List<TableMapping> mappings) throws SQLException {
        target.run(() -> {
            Connection connection = target.connection();
            boolean previous = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                for (TableMapping mapping : mappings) {
                    DuckDbDdlGenerator.ensureSchema(connection, mapping.target.catalog, mapping.target.schema);
                    try (Statement statement = connection.createStatement()) {
                        statement.execute("DROP TABLE IF EXISTS " + mapping.target.qualifiedName());
                    }
                }
                for (TableMapping mapping : mappings) {
                    DuckDbDdlGenerator.createTable(connection, mapping.target);
                }
                connection.commit();
            } catch (SQLException e) {
                try {
                    connection.rollback();
                } catch (SQLException ignored) {
                }
                throw e;
            } finally {
                connection.setAutoCommit(previous);
            }
        });
    }

    public long apply(String jobName, ChangeBatch batch, Map<String, TableMapping> mappings) throws SQLException {
        return apply(jobName, batch, mappings, Integer.MAX_VALUE);
    }

    /**
     * 按 maxRows 拆成多个 SQL 块执行，但所有块处于同一个 DuckDB 事务：中间块不提交，
     * 只有整个源事务应用成功后才统一提交数据和检查点。任一块失败则整批回滚。
     */
    public long apply(String jobName, ChangeBatch batch, Map<String, TableMapping> mappings, int maxRows)
            throws SQLException {
        long rows = target.call(() -> {
            Connection connection = target.connection();
            boolean previousAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            long applied = 0;
            Map<TableMapping, ChangeEvent> touched = new LinkedHashMap<>();
            try {
                List<ChangeEvent> events = batch.events;
                int chunkSize = maxRows <= 0 ? Math.max(1, events.size()) : maxRows;
                for (int offset = 0; offset < events.size(); offset += chunkSize) {
                    int end = Math.min(events.size(), offset + chunkSize);
                    applied += applyEvents(connection, jobName, events.subList(offset, end),
                            mappings, touched);
                }
                for (Map.Entry<TableMapping, ChangeEvent> entry : touched.entrySet()) {
                    TableMapping mapping = entry.getKey();
                    ChangeEvent event = entry.getValue();
                    stateStore.touchTableState(connection, jobName, mapping.source.schema,
                            mapping.source.table, event.op.name(), new Timestamp(event.timestamp));
                }
                stateStore.saveCheckpoint(connection, jobName, batch.position, applied);
                connection.commit();
                return applied;
            } catch (Exception e) {
                try {
                    connection.rollback();
                } catch (SQLException ignored) {
                }
                if (e instanceof SQLException sqlException) {
                    throw sqlException;
                }
                throw new SQLException("failed to apply batch: " + e.getMessage(), e);
            } finally {
                connection.setAutoCommit(previousAutoCommit);
            }
        });
        return rows;
    }

    private long applyEvents(Connection connection, String jobName, List<ChangeEvent> events,
                             Map<String, TableMapping> mappings,
                             Map<TableMapping, ChangeEvent> touched) throws SQLException {
        long applied = 0;
        int index = 0;
        while (index < events.size()) {
            ChangeEvent first = events.get(index);
            TableMapping mapping = mappingFor(mappings, first);
            if (mapping == null) {
                index++;
                continue;
            }
            touched.put(mapping, first);
            int end = index + 1;
            while (end < events.size()
                    && events.get(end).op == first.op
                    && mapping.equals(mappingFor(mappings, events.get(end)))) {
                end++;
            }
            List<ChangeEvent> segment = events.subList(index, end);
            applied += switch (first.op) {
                case INSERT -> applyInsert(connection, mapping, segment);
                case UPDATE -> applyUpdate(connection, mapping, segment);
                case DELETE -> applyDelete(connection, mapping, segment);
                case TRUNCATE -> {
                    DuckDbDdlGenerator.truncate(connection, mapping.target);
                    yield 0;
                }
            };
            index = end;
        }
        return applied;
    }

    private TableMapping mappingFor(Map<String, TableMapping> mappings, ChangeEvent event) {
        return mappings.get((event.sourceSchema + "." + event.sourceTable).toLowerCase(Locale.ROOT));
    }

    // ------------------------------------------------------------------ insert/replace

    private long applyInsert(Connection connection, TableMapping mapping, List<ChangeEvent> events)
            throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>(events.size());
        for (ChangeEvent event : events) {
            rows.add(rowForEvent(mapping, event, true));
        }
        insertRows(connection, mapping, rows);
        return rows.size();
    }

    private long applyUpdate(Connection connection, TableMapping mapping, List<ChangeEvent> events)
            throws SQLException {
        if (mapping.target.primaryKey.isEmpty()) {
            logger.warn("[DBSYNCER][{}] skip UPDATE for {}: no primary key", mapping.jobName, mapping.display());
            return 0;
        }
        long applied = 0;
        List<Map<String, Object>> replaced = new ArrayList<>();
        for (ChangeEvent event : events) {
            if (primaryKeyChanged(mapping, event)) {
                if (!replaced.isEmpty()) {
                    replaceRows(connection, mapping, replaced);
                    applied += replaced.size();
                    replaced.clear();
                }
                deleteByPrimaryKey(connection, mapping, List.of(mapping.mapRow(event.before, true)));
                replaceRows(connection, mapping, List.of(mapping.mapRow(event.after, true)));
                applied++;
            } else {
                replaced.add(mapping.mapRow(event.after, true));
            }
        }
        if (!replaced.isEmpty()) {
            replaceRows(connection, mapping, replaced);
            applied += replaced.size();
        }
        return applied;
    }

    private boolean primaryKeyChanged(TableMapping mapping, ChangeEvent event) {
        if (event.before.isEmpty() || mapping.source.primaryKey.isEmpty()) {
            return false;
        }
        for (String pk : mapping.source.primaryKey) {
            Object before = event.before.get(pk);
            Object after = event.after.get(pk);
            if (!Objects.equals(stringValue(before), stringValue(after))) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ delete

    private long applyDelete(Connection connection, TableMapping mapping, List<ChangeEvent> events)
            throws SQLException {
        if (mapping.target.primaryKey.isEmpty()) {
            logger.warn("[DBSYNCER][{}] skip DELETE for {}: no primary key", mapping.jobName, mapping.display());
            return 0;
        }
        long applied = 0;
        StringBuilder sql = new StringBuilder("DELETE FROM ").append(mapping.target.qualifiedName())
                .append(" WHERE ");
        appendPkWhere(sql, mapping);
        try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            for (ChangeEvent event : events) {
                Map<String, Object> before = mapping.mapRow(event.before, true);
                int index = 1;
                for (String pk : mapping.target.primaryKey) {
                    bind(statement, index++, before.get(pk));
                }
                int deleted = statement.executeUpdate();
                if (deleted == 0) {
                    logger.warn("[DBSYNCER][{}] DELETE affected 0 rows for {}", mapping.jobName, mapping.display());
                }
                applied += deleted;
            }
        }
        return applied;
    }

    private void deleteByPrimaryKey(Connection connection, TableMapping mapping, List<Map<String, Object>> rows)
            throws SQLException {
        List<Map<String, Object>> deduplicated = deduplicate(mapping, rows);
        if (deduplicated.isEmpty()) {
            return;
        }
        int columns = mapping.target.primaryKey.size();
        int chunkRows = Math.max(1, Math.min(MAX_ROWS_PER_STATEMENT, MAX_PARAMS_PER_STATEMENT / columns));
        for (int offset = 0; offset < deduplicated.size(); offset += chunkRows) {
            int size = Math.min(chunkRows, deduplicated.size() - offset);
            StringBuilder sql = new StringBuilder("DELETE FROM ").append(mapping.target.qualifiedName())
                    .append(" AS t USING (VALUES ");
            for (int i = 0; i < size; i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append('(');
                for (int c = 0; c < columns; c++) {
                    if (c > 0) {
                        sql.append(',');
                    }
                    sql.append('?');
                }
                sql.append(')');
            }
            sql.append(") AS v(");
            for (int c = 0; c < columns; c++) {
                if (c > 0) {
                    sql.append(',');
                }
                sql.append(SqlIdentifiers.quote(mapping.target.primaryKey.get(c)));
            }
            sql.append(") WHERE ");
            for (int c = 0; c < columns; c++) {
                if (c > 0) {
                    sql.append(" AND ");
                }
                String pk = mapping.target.primaryKey.get(c);
                sql.append("t.").append(SqlIdentifiers.quote(pk)).append(" = CAST(v.")
                        .append(SqlIdentifiers.quote(pk)).append(" AS ").append(mapping.target.target(pk).duckType)
                        .append(')');
            }
            try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
                int index = 1;
                for (int r = 0; r < size; r++) {
                    Map<String, Object> row = deduplicated.get(offset + r);
                    for (String pk : mapping.target.primaryKey) {
                        bind(statement, index++, row.get(pk));
                    }
                }
                statement.executeUpdate();
            }
        }
    }

    // ------------------------------------------------------------------ SQL builders

    private void insertRows(Connection connection, TableMapping mapping, List<Map<String, Object>> rows)
            throws SQLException {
        insertRows(connection, mapping, rows, "INSERT INTO ");
    }

    private void replaceRows(Connection connection, TableMapping mapping, List<Map<String, Object>> rows)
            throws SQLException {
        insertRows(connection, mapping, rows, "INSERT OR REPLACE INTO ");
    }

    private void insertRows(Connection connection, TableMapping mapping, List<Map<String, Object>> rows,
                            String prefix) throws SQLException {
        List<Map<String, Object>> deduplicated = rows;
        if (deduplicated.isEmpty()) {
            return;
        }
        List<TargetTable.TargetColumn> columns = mapping.target.columns;
        int chunkRows = Math.max(1, Math.min(MAX_ROWS_PER_STATEMENT, MAX_PARAMS_PER_STATEMENT / columns.size()));
        for (int offset = 0; offset < deduplicated.size(); offset += chunkRows) {
            int size = Math.min(chunkRows, deduplicated.size() - offset);
            StringBuilder sql = new StringBuilder(prefix).append(mapping.target.qualifiedName())
                    .append(" (");
            for (int i = 0; i < columns.size(); i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append(SqlIdentifiers.quote(columns.get(i).name));
            }
            sql.append(") SELECT ");
            for (int i = 0; i < columns.size(); i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append("CAST(v.").append(SqlIdentifiers.quote(columns.get(i).name))
                        .append(" AS ").append(columns.get(i).duckType).append(')');
            }
            sql.append(" FROM (VALUES ");
            for (int r = 0; r < size; r++) {
                if (r > 0) {
                    sql.append(',');
                }
                sql.append('(');
                for (int c = 0; c < columns.size(); c++) {
                    if (c > 0) {
                        sql.append(',');
                    }
                    sql.append('?');
                }
                sql.append(')');
            }
            sql.append(") AS v(");
            for (int i = 0; i < columns.size(); i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append(SqlIdentifiers.quote(columns.get(i).name));
            }
            sql.append(')');
            try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
                int index = 1;
                for (int r = 0; r < size; r++) {
                    Map<String, Object> row = deduplicated.get(offset + r);
                    for (TargetTable.TargetColumn column : columns) {
                        bind(statement, index++, row.get(column.name));
                    }
                }
                statement.executeUpdate();
            }
        }
    }

    private void appendPkWhere(StringBuilder sql, TableMapping mapping) {
        for (int i = 0; i < mapping.target.primaryKey.size(); i++) {
            if (i > 0) {
                sql.append(" AND ");
            }
            String pk = mapping.target.primaryKey.get(i);
            sql.append(SqlIdentifiers.quote(pk)).append(" = CAST(? AS ")
                    .append(mapping.target.target(pk).duckType).append(')');
        }
    }

    // ------------------------------------------------------------------ rows

    private Map<String, Object> rowForEvent(TableMapping mapping, ChangeEvent event, boolean includeMissing) {
        return mapping.mapRow(event.after, includeMissing);
    }

    private Map<String, Object> mapRow(TableMapping mapping, Map<String, Object> sourceRow) {
        return mapping.mapRow(sourceRow, true);
    }

    private List<Map<String, Object>> deduplicate(TableMapping mapping, List<Map<String, Object>> rows) {
        if (mapping.target.primaryKey.isEmpty() || rows.size() <= 1) {
            return rows;
        }
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            List<String> key = new ArrayList<>();
            for (String pk : mapping.target.primaryKey) {
                key.add(stringValue(row.get(pk)));
            }
            result.put(key.toString(), row);
        }
        return new ArrayList<>(result.values());
    }

    private static String stringValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof byte[] bytes) {
            return java.util.Arrays.toString(bytes);
        }
        return value.toString();
    }

    private static void bind(PreparedStatement statement, int index, Object value) throws SQLException {
        if (value == null) {
            statement.setNull(index, Types.NULL);
        } else if (value instanceof Timestamp timestamp) {
            statement.setTimestamp(index, timestamp);
        } else if (value instanceof java.time.LocalDateTime dateTime) {
            statement.setTimestamp(index, Timestamp.valueOf(dateTime));
        } else if (value instanceof java.time.LocalDate date) {
            statement.setDate(index, java.sql.Date.valueOf(date));
        } else if (value instanceof java.time.LocalTime time) {
            statement.setTime(index, java.sql.Time.valueOf(time));
        } else if (value instanceof java.time.OffsetDateTime offsetDateTime) {
            statement.setTimestamp(index, Timestamp.from(offsetDateTime.toInstant()));
        } else if (value instanceof java.util.Date date) {
            statement.setTimestamp(index, new Timestamp(date.getTime()));
        } else if (value instanceof byte[] bytes) {
            statement.setBytes(index, bytes);
        } else if (value instanceof BigInteger bigInteger) {
            statement.setBigDecimal(index, new BigDecimal(bigInteger));
        } else if (value instanceof Temporal temporal) {
            statement.setObject(index, temporal);
        } else if (value instanceof Boolean bool) {
            statement.setBoolean(index, bool);
        } else if (value instanceof Number number) {
            statement.setObject(index, number);
        } else {
            statement.setString(index, value.toString());
        }
    }

    // ------------------------------------------------------------------ snapshot

    /** @return true 表示需要执行快照；false 表示 skipIfExists 命中、已直接标记完成。 */
    public boolean beginSnapshot(TableMapping mapping, SyncConfig.SnapshotMode mode) throws SQLException {
        return target.call(() -> {
            Connection connection = target.connection();
            boolean exists = DuckDbDdlGenerator.tableExists(connection, mapping.target.catalog,
                    mapping.target.schema, mapping.target.table);
            if (exists && mode == SyncConfig.SnapshotMode.SKIP_IF_EXISTS
                    && DuckDbDdlGenerator.tableHasRows(connection, mapping.target)) {
                stateStore.upsertTableState(connection, mapping.jobName, mapping.source.schema,
                        mapping.source.table, mapping.target.schema, mapping.target.table,
                        true, 0, null, null);
                return false;
            }
            if (mode == SyncConfig.SnapshotMode.REPLACE) {
                DuckDbDdlGenerator.truncate(connection, mapping.target);
            }
            return true;
        });
    }

    /** 单块快照写入；调用方负责最后一块的 snapshotDone。 */
    public void snapshotChunk(TableMapping mapping, List<Map<String, Object>> rows, long totalRows)
            throws SQLException {
        if (rows.isEmpty()) {
            return;
        }
        target.run(() -> {
            Connection connection = target.connection();
            boolean previous = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                List<Map<String, Object>> targetRows = new ArrayList<>(rows.size());
                for (Map<String, Object> row : rows) {
                    targetRows.add(mapRow(mapping, row));
                }
                insertRows(connection, mapping, targetRows);
                stateStore.upsertTableState(connection, mapping.jobName, mapping.source.schema,
                        mapping.source.table, mapping.target.schema, mapping.target.table,
                        false, totalRows, null, null);
                connection.commit();
            } catch (Exception e) {
                try {
                    connection.rollback();
                } catch (SQLException ignored) {
                }
                if (e instanceof SQLException sqlException) {
                    throw sqlException;
                }
                throw new SQLException("snapshot chunk failed: " + e.getMessage(), e);
            } finally {
                connection.setAutoCommit(previous);
            }
        });
    }

    public void finishSnapshot(TableMapping mapping, long totalRows) throws SQLException {
        target.run(() -> {
            Connection connection = target.connection();
            boolean previous = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                stateStore.upsertTableState(connection, mapping.jobName, mapping.source.schema,
                        mapping.source.table, mapping.target.schema, mapping.target.table,
                        true, totalRows, null, null);
                connection.commit();
            } catch (Exception e) {
                try {
                    connection.rollback();
                } catch (SQLException ignored) {
                }
                if (e instanceof SQLException sqlException) {
                    throw sqlException;
                }
                throw new SQLException("finish snapshot failed: " + e.getMessage(), e);
            } finally {
                connection.setAutoCommit(previous);
            }
        });
    }

    @FunctionalInterface
    public interface DdlAction {
        void run() throws Exception;
    }
}
