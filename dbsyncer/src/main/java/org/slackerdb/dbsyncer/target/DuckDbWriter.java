package org.slackerdb.dbsyncer.target;

import org.slackerdb.dbsyncer.config.SyncConfig;
import org.slackerdb.dbsyncer.model.ChangeBatch;
import org.slackerdb.dbsyncer.model.ChangeEvent;
import org.slackerdb.dbsyncer.model.DdlAction;
import org.slackerdb.dbsyncer.model.DdlWriter;
import org.slackerdb.dbsyncer.model.TableMapping;
import org.slackerdb.dbsyncer.model.TargetTable;
import org.slackerdb.dbsyncer.model.TxPosition;
import org.slackerdb.dbsyncer.state.SyncStateStore;
import org.slackerdb.dbsyncer.util.SqlIdentifiers;
import org.slf4j.Logger;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.temporal.Temporal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.LinkedHashSet;

/**
 * DuckDB 写入器：行经 DuckDB Appender 写入（{@link TargetAppender}），整行替换用 INSERT OR REPLACE / DELETE，
 * 全作业共用一个事务连接。目标是 DuckLake 时没有主键约束，整行替换写成按主键 DELETE + 追加。
 *
 * <p>所有方法都必须经由 {@link DuckDbTarget} 的单写线程执行；DDL 事务上下文按线程保存，
 * 保证一个作业的 DDL 不会被另一个作业看到。</p>
 */
public final class DuckDbWriter implements DdlWriter {

    private static final int MAX_ROWS_PER_STATEMENT = 1000;
    private static final int MAX_PARAMS_PER_STATEMENT = 32_000;

    private final DuckDbTarget target;
    private final SyncStateStore stateStore;
    private final Logger logger;
    /** 写行：直接追加或经临时表追加，见 {@link TargetAppender}；只在 writer 线程使用。 */
    private final TargetAppender appender = new TargetAppender();
    /** 当前线程正在执行的 DDL 事务连接；非 DDL 场景为 null。 */
    private final ThreadLocal<Connection> ddlTransaction = new ThreadLocal<>();
    /** 当前批次所属作业带快照，见 {@link #apply(String, ChangeBatch, Map, int, boolean)}；只在 writer 线程使用。 */
    private boolean snapshottedBatch;

    /** 作业声明了 {@code appendOnly}，源库却来了 UPDATE/DELETE：整批回滚，检查点不动。 */
    public static final class AppendOnlyViolationException extends SQLException {
        private static final long serialVersionUID = 1L;

        AppendOnlyViolationException(TableMapping mapping, ChangeEvent event) {
            super("job [" + mapping.jobName() + "] is appendOnly, but the source sent " + event.op() + " on "
                    + mapping.source().qualifiedName() + ". The batch was rolled back and the checkpoint was not"
                    + " advanced. Remove appendOnly from the job and restart it: the rows written so far stay"
                    + " valid, and the change is applied from the checkpoint");
        }
    }

    /** 源库改/删的行在目标里不存在，见 {@link #apply(String, ChangeBatch, Map, int, boolean)}。 */
    public static final class MissingRowException extends SQLException {
        private static final long serialVersionUID = 1L;

        MissingRowException(String message) {
            super(message);
        }
    }

    /**
     * DuckLake 上有主键的表：一批里的事件按主键归并成净变化，flush 时每张表只写一条 DELETE（删掉所有涉及的主键）
     * 加上最终行的 INSERT。
     *
     * <p>这样写不只是省往返。moraine 有两个缺陷都由"一个事务里删自己刚写的行、或多条 DELETE"触发：
     * 事务删掉自己刚插入的内联行后再写入，剩下的内联行带着事务内的 rowid（10^18 起）提交，表的 next_row_id
     * 也被带偏，之后的 rowid 互相重叠、删除会删错行（静默丢行）；一个事务里两条 DELETE 合起来删空一个已提交的
     * 数据文件时提交失败（"not found: data file"）。归并后同一批不会删到本批插入的行，每张表只有一条 DELETE。
     * 见 docs/DBSYNCER-MYSQL-PLAN.md 第 8.8 节。</p>
     */
    private final Map<TableMapping, NetChanges> netChanges = new LinkedHashMap<>();

    /** 一张表的净变化超过这么多主键就先写下去：这时插入的行远超内联上限，写成数据文件，不会触发上面的缺陷。 */
    static final int NET_FLUSH_KEYS = 30_000;

    private boolean netApplies(TableMapping mapping) throws SQLException {
        return mapping.hasPrimaryKey() && target.isLake(mapping.target().catalog);
    }

    private NetChanges net(TableMapping mapping) {
        return netChanges.computeIfAbsent(mapping, ignored -> new NetChanges());
    }

    /** 每个主键：本批之前目标里应当有没有这一行，以及本批之后的最终行（null 表示删除）。 */
    private static final class NetChanges {
        private final Map<String, Map<String, Object>> keys = new LinkedHashMap<>();
        private final Map<String, Boolean> existedBefore = new LinkedHashMap<>();
        private final Map<String, Map<String, Object>> finalRows = new LinkedHashMap<>();
        /** 最终行里还缺的列（PG 未变化的 TOAST）：flush 时在删除之前从目标里本批之前的那一行读出来。 */
        private final Map<String, Fill> fills = new LinkedHashMap<>();

        void add(TableMapping mapping, ChangeEvent event) {
            switch (event.op()) {
                case INSERT -> put(mapping, mapping.mapRow(event.after(), true), false, true);
                case DELETE -> put(mapping, mapping.mapRow(event.before(), true), true, false);
                case UPDATE -> {
                    Map<String, Object> after = mapping.mapRow(event.after(), true);
                    // PG 主键没变时 UPDATE 不带旧值（before 为空）：不能用 mapRow(.., true)，它会补成一行全 NULL，
                    // 看上去像是改了主键
                    Map<String, Object> before = event.before().isEmpty() ? Map.of()
                            : mapping.mapRow(event.before(), true);
                    boolean keyChanged = !before.isEmpty() && !keyOf(mapping, before).equals(keyOf(mapping, after));
                    Fill fill = fillFor(mapping, event, keyChanged ? before : after, after);
                    if (keyChanged) {
                        put(mapping, before, true, false);
                        put(mapping, after, false, true);
                    } else {
                        put(mapping, after, true, true);
                    }
                    if (fill != null) {
                        fills.put(keyOf(mapping, after), fill);
                    }
                }
                default -> throw new IllegalStateException("unexpected " + event.op());
            }
        }

        /**
         * 缺列的 UPDATE：缺的列取这一行在本批里已知的值；本批还没碰过这一行时，记下从目标里的哪一行（{@code locate}
         * 的主键，改主键时是旧主键）读哪些列。会改 {@code row}。
         */
        private Fill fillFor(TableMapping mapping, ChangeEvent event, Map<String, Object> locate,
                             Map<String, Object> row) {
            Set<String> missing = new LinkedHashSet<>();
            for (TargetTable.TargetColumn column : mapping.target().columns) {
                if (column.sourceName() != null && event.missingColumns().contains(column.sourceName())) {
                    missing.add(column.name());
                }
            }
            if (missing.isEmpty()) {
                return null;
            }
            String from = keyOf(mapping, locate);
            Map<String, Object> known = finalRows.get(from);
            if (known != null) {
                for (String column : missing) {
                    row.put(column, known.get(column));
                }
                Fill earlier = fills.get(from);
                if (earlier == null) {
                    return null;
                }
                Set<String> still = new LinkedHashSet<>(earlier.columns());
                still.retainAll(missing);
                return still.isEmpty() ? null : new Fill(earlier.locate(), still);
            }
            if (keys.containsKey(from)) {
                // 本批里已经删掉了这一行：没有地方可取（源库不会更新已删的行），按缺行处理
                return new Fill(null, missing);
            }
            Map<String, Object> key = new LinkedHashMap<>();
            for (String pk : mapping.target().primaryKey) {
                key.put(pk, locate.get(pk));
            }
            return new Fill(key, missing);
        }

        private void put(TableMapping mapping, Map<String, Object> row, boolean existed, boolean present) {
            String key = keyOf(mapping, row);
            keys.putIfAbsent(key, row);
            existedBefore.putIfAbsent(key, existed);
            fills.remove(key);
            if (present) {
                finalRows.put(key, row);
            } else {
                finalRows.remove(key);
            }
        }

        int size() {
            return keys.size();
        }
    }

    /** @param locate 目标里本批之前那一行的主键（null 表示无处可取）；@param columns 要读的目标列 */
    private record Fill(Map<String, Object> locate, Set<String> columns) {
    }

    /** 写下一张表的净变化：删掉涉及的所有主键（一条语句），插入最终行；核对删掉的行数。 */
    private void flushNet(Connection connection, TableMapping mapping) throws SQLException {
        NetChanges changes = netChanges.remove(mapping);
        if (changes == null || changes.size() == 0) {
            return;
        }
        List<Map<String, Object>> keys = new ArrayList<>(changes.keys.values());
        long expected = changes.existedBefore.values().stream().filter(Boolean::booleanValue).count();
        // 缺的列要在删除之前读出来：之后旧行就没了
        fillMissingColumns(connection, mapping, changes);
        long deleted = deleteByPrimaryKey(connection, mapping, keys,
                Math.max(1, MAX_PARAMS_PER_STATEMENT / mapping.target().primaryKey.size()));
        if (deleted < expected) {
            missingRow(mapping, "UPDATE/DELETE", (expected - deleted) + " of " + expected + " keys ("
                    + absentKeys(mapping, keys) + ")");
        } else if (deleted > expected) {
            unexpectedRow(mapping, (deleted - expected) + " of " + (keys.size() - expected) + " inserted keys");
        }
        insertRows(connection, mapping, new ArrayList<>(changes.finalRows.values()), "INSERT INTO ");
    }

    /**
     * 把最终行里缺的列（PG 未变化的 TOAST）从目标表里本批之前的行读出来，一批一条查询（按主键 JOIN）。
     * 原来每个这样的事件单独 {@code UPDATE}，DuckLake 没有索引，每条都扫一遍整张表，写入跟不上源库。
     * 值按文本读出（BLOB 按字节），插入时与其他行一样 {@code CAST} 回列类型。
     */
    private void fillMissingColumns(Connection connection, TableMapping mapping, NetChanges changes)
            throws SQLException {
        if (changes.fills.isEmpty()) {
            return;
        }
        List<String> pks = mapping.target().primaryKey;
        Set<String> columns = new LinkedHashSet<>();
        Map<String, Map<String, Object>> locates = new LinkedHashMap<>();
        for (Fill fill : changes.fills.values()) {
            columns.addAll(fill.columns());
            if (fill.locate() != null) {
                locates.put(keyOf(mapping, fill.locate()), fill.locate());
            }
        }
        Map<String, Map<String, Object>> found = new LinkedHashMap<>();
        List<Map<String, Object>> wanted = new ArrayList<>(locates.values());
        int chunkRows = Math.max(1, Math.min(MAX_ROWS_PER_STATEMENT, MAX_PARAMS_PER_STATEMENT / pks.size()));
        for (int offset = 0; offset < wanted.size(); offset += chunkRows) {
            int size = Math.min(chunkRows, wanted.size() - offset);
            StringBuilder sql = new StringBuilder("SELECT ");
            for (int i = 0; i < pks.size(); i++) {
                sql.append(i > 0 ? ", " : "").append("t.").append(SqlIdentifiers.quote(pks.get(i)));
            }
            for (String column : columns) {
                boolean blob = "BLOB".equalsIgnoreCase(mapping.target().target(column).duckType());
                sql.append(", ").append(blob ? "t." + SqlIdentifiers.quote(column)
                        : "CAST(t." + SqlIdentifiers.quote(column) + " AS VARCHAR)");
            }
            sql.append(" FROM ").append(mapping.target().qualifiedName()).append(" AS t JOIN (VALUES ");
            appendValueRows(sql, size, pks.size());
            sql.append(") AS v(");
            for (int i = 0; i < pks.size(); i++) {
                sql.append(i > 0 ? "," : "").append(SqlIdentifiers.quote(pks.get(i)));
            }
            sql.append(") ON ");
            for (int i = 0; i < pks.size(); i++) {
                String pk = pks.get(i);
                sql.append(i > 0 ? " AND " : "").append("t.").append(SqlIdentifiers.quote(pk)).append(" = CAST(v.")
                        .append(SqlIdentifiers.quote(pk)).append(" AS ")
                        .append(mapping.target().target(pk).duckType()).append(')');
            }
            try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
                int index = 1;
                for (int r = 0; r < size; r++) {
                    for (String pk : pks) {
                        bind(statement, index++, wanted.get(offset + r).get(pk));
                    }
                }
                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        int i = 1;
                        for (String pk : pks) {
                            row.put(pk, rs.getObject(i++));
                        }
                        Map<String, Object> values = new LinkedHashMap<>();
                        for (String column : columns) {
                            boolean blob = "BLOB".equalsIgnoreCase(mapping.target().target(column).duckType());
                            values.put(column, blob ? rs.getBytes(i++) : rs.getString(i++));
                        }
                        found.put(keyOf(mapping, row), values);
                    }
                }
            }
        }
        int absent = 0;
        for (Map.Entry<String, Fill> entry : changes.fills.entrySet()) {
            Map<String, Object> row = changes.finalRows.get(entry.getKey());
            if (row == null) {
                continue;
            }
            Fill fill = entry.getValue();
            Map<String, Object> values = fill.locate() == null ? null : found.get(keyOf(mapping, fill.locate()));
            if (values == null) {
                absent++;
            }
            for (String column : fill.columns()) {
                row.put(column, values == null ? null : values.get(column));
            }
        }
        if (absent > 0) {
            // 带快照的作业：删除的行数核对会让整批失败（这些行本应存在）；只做 CDC 的作业按旧行为补 NULL
            logger.warn("[DBSYNCER][{}] {} UPDATE(s) on {} without their unchanged TOAST columns matched no row;"
                    + " those columns are written as NULL", mapping.jobName(), absent, mapping.display());
        }
        changes.fills.clear();
    }

    /** INSERT 的主键在目标里已经有一行：要求命中时让整批失败（目标与快照不一致），否则只告警。 */
    private void unexpectedRow(TableMapping mapping, String what) throws SQLException {
        if (snapshottedBatch) {
            throw new MissingRowException("INSERT found existing rows in " + mapping.target().qualifiedName()
                    + " for " + what + ", although the snapshot and the checkpoint agree that the source had none."
                    + " The batch was rolled back and the checkpoint was not advanced; a resync rebuilds the target");
        }
        logger.warn("[DBSYNCER][{}] INSERT replaced {} existing rows in {}", mapping.jobName(), what,
                mapping.display());
    }

    /** 没有命中行：要求命中时让整批失败，否则只告警（旧行为）。 */
    private void missingRow(TableMapping mapping, String operation, Object key) throws SQLException {
        if (snapshottedBatch && target.isLake(mapping.target().catalog)) {
            throw new MissingRowException(operation + " matched no row in " + mapping.target().qualifiedName()
                    + " for " + key + ", although the snapshot and the checkpoint agree that the source had it."
                    + " The batch was rolled back and the checkpoint was not advanced. On DuckLake this is how a"
                    + " failed read of inlined rows shows; restarting the primary clears it, and a resync rebuilds"
                    + " the target if the row is really missing");
        }
        logger.warn("[DBSYNCER][{}] {} affected 0 rows for {}", mapping.jobName(), operation, mapping.display());
    }

    /** 测试用：写行走了哪条路。 */
    TargetAppender appender() {
        return appender;
    }

    public DuckDbWriter(DuckDbTarget target, SyncStateStore stateStore, Logger logger) {
        this.target = target;
        this.stateStore = stateStore;
        this.logger = logger;
    }

    // ------------------------------------------------------------------ DDL

    public void addColumn(TableMapping mapping, TargetTable.TargetColumn column) throws SQLException {
        runDdl(() -> DuckDbDdlGenerator.addColumnIfMissing(target.connection(), mapping.target(),
                column.name(), column.duckType()));
        logger.info("[DBSYNCER][{}] target column added: {}.{} {}",
                mapping.jobName(), mapping.target().table, column.name(), column.duckType());
    }

    public void dropColumn(TableMapping mapping, String column) throws SQLException {
        runDdl(() -> {
            try (Statement statement = target.connection().createStatement()) {
                statement.execute("ALTER TABLE " + mapping.target().qualifiedName()
                        + " DROP COLUMN IF EXISTS " + SqlIdentifiers.quote(column));
            }
        });
        logger.info("[DBSYNCER][{}] target column dropped: {}.{}",
                mapping.jobName(), mapping.target().table, column);
    }

    public void renameColumn(TableMapping mapping, String oldName, String newName) throws SQLException {
        runDdl(() -> {
            try (Statement statement = target.connection().createStatement()) {
                statement.execute("ALTER TABLE " + mapping.target().qualifiedName()
                        + " RENAME COLUMN " + SqlIdentifiers.quote(oldName)
                        + " TO " + SqlIdentifiers.quote(newName));
            }
        });
        logger.info("[DBSYNCER][{}] target column renamed: {}.{} -> {}",
                mapping.jobName(), mapping.target().table, oldName, newName);
    }

    public void alterColumnType(TableMapping mapping, String column, String duckType) throws SQLException {
        runDdl(() -> {
            try (Statement statement = target.connection().createStatement()) {
                statement.execute("ALTER TABLE " + mapping.target().qualifiedName()
                        + " ALTER COLUMN " + SqlIdentifiers.quote(column) + " TYPE " + duckType);
            }
        });
        logger.info("[DBSYNCER][{}] target column type changed: {}.{} {}",
                mapping.jobName(), mapping.target().table, column, duckType);
    }

    public void truncateTable(TableMapping mapping) throws SQLException {
        runDdl(() -> DuckDbDdlGenerator.truncate(target.connection(), mapping.target()));
    }

    public void dropTable(TableMapping mapping) throws SQLException {
        runDdl(() -> {
            try (Statement statement = target.connection().createStatement()) {
                statement.execute("DROP TABLE IF EXISTS " + mapping.target().qualifiedName());
            }
        });
    }

    public void renameTable(TableMapping mapping, TargetTable newTarget) throws SQLException {
        runDdl(() -> {
            try (Statement statement = target.connection().createStatement()) {
                statement.execute("ALTER TABLE " + mapping.target().qualifiedName()
                        + " RENAME TO " + SqlIdentifiers.quote(newTarget.table));
            }
        });
    }

    /** DDL 与检查点在同一 DuckDB 事务内提交，避免 DDL 已生效但位点未推进。 */
    public void applyDdlTransaction(String jobName, TxPosition position, DdlAction action) throws SQLException {
        target.run(() -> {
            Connection connection = target.connection();
            boolean previous = connection.getAutoCommit();
            connection.setAutoCommit(false);
            ddlTransaction.set(connection);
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
                ddlTransaction.remove();
                connection.setAutoCommit(previous);
            }
        });
    }

    /**
     * 保存作业当前全部映射的源表结构。在 {@link #applyDdlTransaction} 内调用时与 DDL、检查点同一事务提交。
     */
    @Override
    public void saveSourceLayouts(String jobName, java.util.Collection<TableMapping> mappings) throws SQLException {
        saveSourceLayouts(jobName, mappings, null);
    }

    /** @param configHash 作业配置指纹；null 沿用已保存的 */
    public void saveSourceLayouts(String jobName, java.util.Collection<TableMapping> mappings, String configHash)
            throws SQLException {
        List<org.slackerdb.dbsyncer.model.SourceTable> tables = new ArrayList<>();
        for (TableMapping mapping : mappings) {
            tables.add(mapping.source());
        }
        Connection inTransaction = ddlTransaction.get();
        if (inTransaction != null) {
            stateStore.saveSourceLayouts(inTransaction, jobName, tables, configHash);
            return;
        }
        target.run(() -> stateStore.saveSourceLayouts(target.connection(), jobName, tables, configHash));
    }

    /** DDL 已在事务中就地执行；否则提交到 DuckDB 单写线程。 */
    private void runDdl(DuckDbTarget.SqlRunnable action) throws SQLException {
        // 表结构变了：Appender 下次重新读目标表的列
        DuckDbTarget.SqlRunnable ddl = () -> {
            appender.forgetLayouts();
            action.run();
        };
        if (ddlTransaction.get() != null) {
            ddl.run();
        } else {
            target.run(ddl);
        }
    }

    // ------------------------------------------------------------------ 建表

    public void prepare(List<TableMapping> mappings) throws SQLException {
        runDdl(() -> {
            Connection connection = target.connection();
            for (TableMapping mapping : mappings) {
                DuckDbDdlGenerator.ensureSchema(connection, mapping.target().catalog,
                        mapping.target().schema);
                DuckDbDdlGenerator.createTable(connection, mapping.target());
            }
        });
    }

    /** resync：在同一事务内删除并重建所有目标表。 */
    public void rebuild(List<TableMapping> mappings) throws SQLException {
        if (ddlTransaction.get() != null) {
            throw new IllegalStateException("rebuild() must not run inside a DDL transaction");
        }
        target.run(() -> {
            Connection connection = target.connection();
            appender.forgetLayouts();
            boolean previous = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                for (TableMapping mapping : mappings) {
                    DuckDbDdlGenerator.ensureSchema(connection, mapping.target().catalog,
                            mapping.target().schema);
                    try (Statement statement = connection.createStatement()) {
                        statement.execute("DROP TABLE IF EXISTS " + mapping.target().qualifiedName());
                    }
                }
                for (TableMapping mapping : mappings) {
                    DuckDbDdlGenerator.createTable(connection, mapping.target());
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

    // ------------------------------------------------------------------ DML

    /**
     * 按 maxRows 拆成多个 SQL 块执行，但所有块处于同一个 DuckDB 事务：中间块不提交，
     * 只有整个源事务应用成功后才统一提交数据和检查点。任一块失败则整批回滚。
     */
    public long apply(String jobName, ChangeBatch batch, Map<String, TableMapping> mappings, int maxRows)
            throws SQLException {
        return apply(jobName, batch, mappings, maxRows, false);
    }

    /**
     * @param snapshotted 作业带快照（快照与检查点一致）：目标里一定有源库要改、要删的每一行。
     *                    目标是 DuckLake 时，没有命中行的 UPDATE/DELETE 让整批失败（{@link MissingRowException}），
     *                    而不是告警后推进检查点：这正是 DuckLake 读不到内联行时的表现，
     *                    见 docs/DUCKLAKE-INLINE-CACHE-BUG.md
     */
    public long apply(String jobName, ChangeBatch batch, Map<String, TableMapping> mappings, int maxRows,
                      boolean snapshotted) throws SQLException {
        return target.call(() -> {
            Connection connection = target.connection();
            snapshottedBatch = snapshotted;
            appender.forgetLayouts();
            boolean previousAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            netChanges.clear();
            try {
                long applied = applyInTransaction(connection, jobName, batch, mappings, maxRows);
                stateStore.saveCheckpoint(connection, jobName, batch.position(), applied);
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
                netChanges.clear();
                snapshottedBatch = false;
                connection.setAutoCommit(previousAutoCommit);
            }
        });
    }

    /** 在调用方的事务里写一批事件（不提交、不写检查点）。 */
    private long applyInTransaction(Connection connection, String jobName, ChangeBatch batch,
                                    Map<String, TableMapping> mappings, int maxRows) throws SQLException {
        long applied = 0;
        Map<TableMapping, ChangeEvent> touched = new LinkedHashMap<>();
        List<ChangeEvent> events = batch.events();
        int chunkSize = maxRows <= 0 ? Math.max(1, events.size()) : maxRows;
        for (int offset = 0; offset < events.size(); offset += chunkSize) {
            int end = Math.min(events.size(), offset + chunkSize);
            // 溢出到磁盘的大事务只能顺序读：先把这一块读进内存（applyEvents 会前后来回看）。
            List<ChangeEvent> chunk = events instanceof org.slackerdb.dbsyncer.model.SpillableEventList
                    ? new ArrayList<>(events.subList(offset, end)) : events.subList(offset, end);
            applied += applyEvents(connection, jobName, chunk, mappings, touched);
        }
        for (TableMapping mapping : new ArrayList<>(netChanges.keySet())) {
            flushNet(connection, mapping);
        }
        for (Map.Entry<TableMapping, ChangeEvent> entry : touched.entrySet()) {
            TableMapping mapping = entry.getKey();
            ChangeEvent event = entry.getValue();
            stateStore.touchTableState(connection, jobName, mapping.source().schema,
                    mapping.source().table, event.op().name(), new Timestamp(event.timestamp()));
        }
        return applied;
    }

    /**
     * 跟随源表结构变化（PostgreSQL）：一个目标事务里依次执行 {@code before}（改目标表）、写入 {@code batch}
     * （带结构变化的源事务，可为 null）、{@code after}（回填、保存新结构），最后写检查点 {@code position}。
     * {@code before}/{@code after} 里调用的 DDL、{@link #backfill}、{@link #saveSourceLayouts} 都在这个事务里执行。
     * 中途失败整体回滚，检查点不动，重启后从上一个检查点重新跟随。
     *
     * @return 写入的事件数
     */
    public long applySchemaChange(String jobName, ChangeBatch batch, Map<String, TableMapping> mappings,
                                  TxPosition position, int maxRows, boolean snapshotted,
                                  DdlAction before, DdlAction after) throws SQLException {
        return target.call(() -> {
            Connection connection = target.connection();
            boolean previousAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            ddlTransaction.set(connection);
            snapshottedBatch = snapshotted;
            appender.forgetLayouts();
            netChanges.clear();
            try {
                before.run();
                long applied = batch == null ? 0 : applyInTransaction(connection, jobName, batch, mappings, maxRows);
                after.run();
                stateStore.saveCheckpoint(connection, jobName, position, applied);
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
                throw new SQLException("schema change failed: " + e.getMessage(), e);
            } finally {
                netChanges.clear();
                snapshottedBatch = false;
                ddlTransaction.remove();
                connection.setAutoCommit(previousAutoCommit);
            }
        });
    }

    /**
     * 回填：按主键把 {@code columns}（目标列名）改成 {@code rows} 里的值（目标行，至少含主键列和这些列）。
     * 只能在 {@link #applySchemaChange} 的事务里调用。目标里没有的主键（源库之后新插入、稍后由流写入的行）跳过。
     *
     * @return 改到的行数
     */
    public long backfill(TableMapping mapping, List<String> columns, List<Map<String, Object>> rows)
            throws SQLException {
        Connection connection = ddlTransaction.get();
        if (connection == null) {
            throw new IllegalStateException("backfill must run inside applySchemaChange");
        }
        if (rows.isEmpty() || columns.isEmpty()) {
            return 0;
        }
        List<TargetTable.TargetColumn> keys = new ArrayList<>();
        for (String pk : mapping.target().primaryKey) {
            keys.add(mapping.target().target(pk));
        }
        List<TargetTable.TargetColumn> values = new ArrayList<>();
        for (String column : columns) {
            values.add(mapping.target().target(column));
        }
        List<TargetTable.TargetColumn> all = new ArrayList<>(keys);
        all.addAll(values);
        int chunkRows = Math.max(1, Math.min(MAX_ROWS_PER_STATEMENT, MAX_PARAMS_PER_STATEMENT / all.size()));
        long updated = 0;
        for (int offset = 0; offset < rows.size(); offset += chunkRows) {
            int size = Math.min(chunkRows, rows.size() - offset);
            StringBuilder sql = new StringBuilder("UPDATE ").append(mapping.target().qualifiedName())
                    .append(" AS t SET ");
            for (int i = 0; i < values.size(); i++) {
                String name = SqlIdentifiers.quote(values.get(i).name());
                sql.append(i > 0 ? ", " : "").append(name).append(" = CAST(v.").append(name).append(" AS ")
                        .append(values.get(i).duckType()).append(')');
            }
            sql.append(" FROM (VALUES ");
            appendValueRows(sql, size, all.size());
            sql.append(") AS v(");
            appendColumnList(sql, all);
            sql.append(") WHERE ");
            for (int i = 0; i < keys.size(); i++) {
                String name = SqlIdentifiers.quote(keys.get(i).name());
                sql.append(i > 0 ? " AND " : "").append("t.").append(name).append(" = CAST(v.").append(name)
                        .append(" AS ").append(keys.get(i).duckType()).append(')');
            }
            try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
                int index = 1;
                for (int r = 0; r < size; r++) {
                    Map<String, Object> row = rows.get(offset + r);
                    for (TargetTable.TargetColumn column : all) {
                        bind(statement, index++, row.get(column.name()));
                    }
                }
                updated += statement.executeUpdate();
            }
        }
        return updated;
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
                logger.debug("[DBSYNCER][{}] skip event for unmapped table {}.{}", jobName,
                        first.sourceSchema(), first.sourceTable());
                index++;
                continue;
            }
            touched.put(mapping, first);
            if (mapping.appendOnly() && (first.op() == ChangeEvent.Op.UPDATE || first.op() == ChangeEvent.Op.DELETE)) {
                throw new AppendOnlyViolationException(mapping, first);
            }
            // 只追加的作业：INSERT 直接追加，不按主键归并、不先 DELETE
            if (!mapping.appendOnly() && netApplies(mapping)) {
                if (first.op() == ChangeEvent.Op.TRUNCATE) {
                    flushNet(connection, mapping);
                    DuckDbDdlGenerator.truncate(connection, mapping.target());
                } else {
                    // 缺列的 UPDATE（PG 未变化的 TOAST）也归并：缺的列在 flush 时从目标里的旧行读（fillMissingColumns）
                    net(mapping).add(mapping, first);
                    applied++;
                    if (net(mapping).size() >= NET_FLUSH_KEYS) {
                        flushNet(connection, mapping);
                    }
                }
                index++;
                continue;
            }
            int end = index + 1;
            while (end < events.size()
                    && events.get(end).op() == first.op()
                    && mapping.equals(mappingFor(mappings, events.get(end)))) {
                end++;
            }
            List<ChangeEvent> segment = events.subList(index, end);
            applied += switch (first.op()) {
                case INSERT -> applyInsert(connection, mapping, segment);
                case UPDATE -> applyUpdate(connection, mapping, segment);
                case DELETE -> applyDelete(connection, mapping, segment);
                case TRUNCATE -> {
                    DuckDbDdlGenerator.truncate(connection, mapping.target());
                    yield 0;
                }
            };
            index = end;
        }
        return applied;
    }

    private TableMapping mappingFor(Map<String, TableMapping> mappings, ChangeEvent event) {
        return mappings.get((event.sourceSchema() + "." + event.sourceTable()).toLowerCase(Locale.ROOT));
    }

    private long applyInsert(Connection connection, TableMapping mapping, List<ChangeEvent> events)
            throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>(events.size());
        for (ChangeEvent event : events) {
            rows.add(mapping.mapRow(event.after(), true));
        }
        // 一律追加：不做主键冲突检查（比 upsert 快得多）；源端主键保证同一段不会重复。
        insertRows(connection, mapping, rows, "INSERT INTO ");
        return rows.size();
    }

    private long applyUpdate(Connection connection, TableMapping mapping, List<ChangeEvent> events)
            throws SQLException {
        if (!mapping.hasPrimaryKey()) {
            long applied = 0;
            for (ChangeEvent event : events) {
                applied += updateOneRowWithoutKey(connection, mapping, event);
            }
            return applied;
        }
        long applied = 0;
        List<Map<String, Object>> replaced = new ArrayList<>();
        for (ChangeEvent event : events) {
            if (primaryKeyChanged(mapping, event) && event.missingColumns().isEmpty()) {
                applied += flushReplaced(connection, mapping, replaced);
                Map<String, Object> before = mapping.mapRow(event.before(), true);
                if (deleteByPrimaryKey(connection, mapping, List.of(before)) == 0) {
                    missingRow(mapping, "UPDATE", keyOf(mapping, before));
                }
                // 新主键在目标里本来就不该存在：只替换、不要求命中
                replaceRows(connection, mapping, List.of(mapping.mapRow(event.after(), true)), false);
                applied++;
            } else if (event.missingColumns().isEmpty()) {
                replaced.add(mapping.mapRow(event.after(), true));
            } else {
                // 事件里缺少未变化的列（PG 未变化的 TOAST，改主键时也会缺）：整行替换会把它们写成 null。
                applied += flushReplaced(connection, mapping, replaced);
                applied += updatePartialRow(connection, mapping, event);
            }
        }
        applied += flushReplaced(connection, mapping, replaced);
        return applied;
    }

    private long flushReplaced(Connection connection, TableMapping mapping,
                               List<Map<String, Object>> replaced) throws SQLException {
        if (replaced.isEmpty()) {
            return 0;
        }
        long size = replaced.size();
        replaceRows(connection, mapping, replaced);
        replaced.clear();
        return size;
    }

    /**
     * 只更新事件里真实出现的列，保留目标表里未随事件下发的值；目标行不存在时补插一行。
     * 主键也变了时（PG 改主键、大字段没变）按旧主键找到行、连主键一起改，未下发的列从旧行带过来。
     */
    private long updatePartialRow(Connection connection, TableMapping mapping, ChangeEvent event)
            throws SQLException {
        Map<String, Object> row = mapping.mapRow(event.after(), false);
        for (String pk : mapping.target().primaryKey) {
            if (row.get(pk) == null) {
                logger.warn("[DBSYNCER][{}] skip UPDATE for {}: primary key [{}] missing from event",
                        mapping.jobName(), mapping.display(), pk);
                return 0;
            }
        }
        boolean keyChanged = primaryKeyChanged(mapping, event);
        Map<String, Object> locate = keyChanged ? mapping.mapRow(event.before(), true) : row;
        List<String> assignments = new ArrayList<>();
        List<Object> values = new ArrayList<>();
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (!keyChanged && isPrimaryKeyColumn(mapping, entry.getKey())) {
                continue;
            }
            assignments.add(SqlIdentifiers.quote(entry.getKey()) + " = CAST(? AS "
                    + mapping.target().target(entry.getKey()).duckType() + ")");
            values.add(entry.getValue());
        }
        if (assignments.isEmpty()) {
            return 0;
        }
        StringBuilder sql = new StringBuilder("UPDATE ").append(mapping.target().qualifiedName())
                .append(" SET ").append(String.join(", ", assignments)).append(" WHERE ");
        appendPkWhere(sql, mapping);
        int updated;
        try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            int index = 1;
            for (Object value : values) {
                bind(statement, index++, value);
            }
            for (String pk : mapping.target().primaryKey) {
                bind(statement, index++, locate.get(pk));
            }
            updated = statement.executeUpdate();
        }
        if (updated == 0) {
            missingRow(mapping, "UPDATE", keyOf(mapping, locate));
            // 目标行不存在（例如快照未覆盖该行）：按事件里的已知列补插，缺失列为 null。
            replaceRows(connection, mapping, List.of(mapping.mapRow(event.after(), true)), false);
            return 1;
        }
        return updated;
    }

    private static boolean isPrimaryKeyColumn(TableMapping mapping, String column) {
        for (String pk : mapping.target().primaryKey) {
            if (pk.equalsIgnoreCase(column)) {
                return true;
            }
        }
        return false;
    }

    private boolean primaryKeyChanged(TableMapping mapping, ChangeEvent event) {
        if (event.before().isEmpty() || !mapping.hasPrimaryKey()) {
            return false;
        }
        for (String pk : mapping.target().primaryKey) {
            String sourceColumn = mapping.sourceColumnOf(pk);
            if (sourceColumn == null) {
                continue;
            }
            Object before = event.before().get(sourceColumn);
            Object after = event.after().get(sourceColumn);
            if (!Objects.equals(stringValue(before), stringValue(after))) {
                return true;
            }
        }
        return false;
    }

    private long applyDelete(Connection connection, TableMapping mapping, List<ChangeEvent> events)
            throws SQLException {
        if (!mapping.hasPrimaryKey()) {
            long applied = 0;
            for (ChangeEvent event : events) {
                applied += deleteOneRowWithoutKey(connection, mapping, event);
            }
            return applied;
        }
        long applied = 0;
        StringBuilder sql = new StringBuilder("DELETE FROM ").append(mapping.target().qualifiedName())
                .append(" WHERE ");
        appendPkWhere(sql, mapping);
        try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            for (ChangeEvent event : events) {
                Map<String, Object> before = mapping.mapRow(event.before(), true);
                int index = 1;
                for (String pk : mapping.target().primaryKey) {
                    bind(statement, index++, before.get(pk));
                }
                int deleted = statement.executeUpdate();
                if (deleted == 0) {
                    missingRow(mapping, "DELETE", keyOf(mapping, before));
                }
                applied += deleted;
            }
        }
        return applied;
    }

    /** @return 删掉的行数 */
    private long deleteByPrimaryKey(Connection connection, TableMapping mapping,
                                    List<Map<String, Object>> rows) throws SQLException {
        return deleteByPrimaryKey(connection, mapping, rows, MAX_ROWS_PER_STATEMENT);
    }

    /** @param maxRowsPerStatement 一条 DELETE 最多带多少个主键（还受参数个数上限约束） */
    private long deleteByPrimaryKey(Connection connection, TableMapping mapping,
                                    List<Map<String, Object>> rows, int maxRowsPerStatement) throws SQLException {
        List<Map<String, Object>> deduplicated = deduplicate(mapping, rows);
        long deleted = 0;
        if (deduplicated.isEmpty()) {
            return deleted;
        }
        int columns = mapping.target().primaryKey.size();
        int chunkRows = Math.max(1, Math.min(maxRowsPerStatement,
                MAX_PARAMS_PER_STATEMENT / columns));
        for (int offset = 0; offset < deduplicated.size(); offset += chunkRows) {
            int size = Math.min(chunkRows, deduplicated.size() - offset);
            StringBuilder sql = new StringBuilder("DELETE FROM ").append(mapping.target().qualifiedName())
                    .append(" AS t USING (VALUES ");
            appendValueRows(sql, size, columns);
            sql.append(") AS v(");
            for (int c = 0; c < columns; c++) {
                if (c > 0) {
                    sql.append(',');
                }
                sql.append(SqlIdentifiers.quote(mapping.target().primaryKey.get(c)));
            }
            sql.append(") WHERE ");
            for (int c = 0; c < columns; c++) {
                if (c > 0) {
                    sql.append(" AND ");
                }
                String pk = mapping.target().primaryKey.get(c);
                sql.append("t.").append(SqlIdentifiers.quote(pk)).append(" = CAST(v.")
                        .append(SqlIdentifiers.quote(pk)).append(" AS ")
                        .append(mapping.target().target(pk).duckType()).append(')');
            }
            try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
                int index = 1;
                for (int r = 0; r < size; r++) {
                    Map<String, Object> row = deduplicated.get(offset + r);
                    for (String pk : mapping.target().primaryKey) {
                        bind(statement, index++, row.get(pk));
                    }
                }
                deleted += statement.executeUpdate();
            }
        }
        return deleted;
    }

    // ------------------------------------------------------------------ SQL builders

    /**
     * 按主键整行替换。DuckLake 没有主键约束，{@code INSERT OR REPLACE} 不可用：先按主键删掉旧行再插入
     * （同一批里同一主键只保留最后一行）。要求命中时，每个主键都必须删到一行，见 {@link #missingRow}。
     */
    private void replaceRows(Connection connection, TableMapping mapping,
                             List<Map<String, Object>> rows) throws SQLException {
        replaceRows(connection, mapping, rows, true);
    }

    /** @param existing 这些主键在目标里应当已经存在（UPDATE 的整行替换），见 {@link #missingRow} */
    private void replaceRows(Connection connection, TableMapping mapping,
                             List<Map<String, Object>> rows, boolean existing) throws SQLException {
        if (!target.isLake(mapping.target().catalog)) {
            insertRows(connection, mapping, rows, "INSERT OR REPLACE INTO ");
            return;
        }
        List<Map<String, Object>> deduplicated = deduplicate(mapping, rows);
        long deleted = deleteByPrimaryKey(connection, mapping, deduplicated);
        if (existing && deleted < deduplicated.size()) {
            missingRow(mapping, "UPDATE", (deduplicated.size() - deleted) + " of " + deduplicated.size()
                    + " keys (" + absentKeys(mapping, deduplicated) + ")");
        }
        insertRows(connection, mapping, deduplicated, "INSERT INTO ");
    }

    /**
     * 诊断：这些主键里哪些不在目标表已提交的数据里。用独立连接查（写入事务里已经删掉了），
     * 本批前面才插入的行也会列出来。查询失败时返回原因，不影响主错误。
     */
    private String absentKeys(TableMapping mapping, List<Map<String, Object>> rows) {
        if (!snapshottedBatch) {
            return "not checked";
        }
        Map<String, Map<String, Object>> wanted = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            wanted.put(keyOf(mapping, row), row);
        }
        StringBuilder sql = new StringBuilder("SELECT ");
        List<String> pks = mapping.target().primaryKey;
        for (int i = 0; i < pks.size(); i++) {
            sql.append(i > 0 ? ", " : "").append(SqlIdentifiers.quote(pks.get(i)));
        }
        sql.append(" FROM ").append(mapping.target().qualifiedName()).append(" WHERE ");
        int index = 0;
        for (Map<String, Object> ignored : wanted.values()) {
            sql.append(index++ > 0 ? " OR (" : "(");
            appendPkWhere(sql, mapping);
            sql.append(')');
        }
        try (Connection detached = target.detachedConnection();
             PreparedStatement statement = detached.prepareStatement(sql.toString())) {
            int parameter = 1;
            for (Map<String, Object> row : wanted.values()) {
                for (String pk : pks) {
                    bind(statement, parameter++, row.get(pk));
                }
            }
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> found = new LinkedHashMap<>();
                    for (int i = 0; i < pks.size(); i++) {
                        found.put(pks.get(i), rs.getObject(i + 1));
                    }
                    wanted.remove(keyOf(mapping, found));
                }
            }
            List<String> absent = new ArrayList<>(wanted.keySet());
            return "absent from the committed table: " + (absent.size() > 20
                    ? absent.subList(0, 20) + " and " + (absent.size() - 20) + " more" : absent);
        } catch (SQLException e) {
            return "cannot check which: " + e.getMessage();
        }
    }

    private static String keyOf(TableMapping mapping, Map<String, Object> row) {
        List<String> parts = new ArrayList<>();
        for (String pk : mapping.target().primaryKey) {
            parts.add(pk + "=" + stringValue(row.get(pk)));
        }
        return "key (" + String.join(", ", parts) + ")";
    }

    /**
     * 写行：先经 Appender（{@link TargetAppender}），值表示不了时退回 {@code VALUES} 语句。
     *
     * @param prefix {@code "INSERT INTO "} 或 {@code "INSERT OR REPLACE INTO "}
     */
    private void insertRows(Connection connection, TableMapping mapping, List<Map<String, Object>> rows,
                            String prefix) throws SQLException {
        if (rows.isEmpty()) {
            return;
        }
        if (appender.write(connection, mapping.target(), rows, prefix) != TargetAppender.Path.STATEMENT) {
            return;
        }
        List<TargetTable.TargetColumn> columns = mapping.target().columns;
        int chunkRows = Math.max(1, Math.min(MAX_ROWS_PER_STATEMENT,
                MAX_PARAMS_PER_STATEMENT / columns.size()));
        for (int offset = 0; offset < rows.size(); offset += chunkRows) {
            int size = Math.min(chunkRows, rows.size() - offset);
            StringBuilder sql = new StringBuilder(prefix).append(mapping.target().qualifiedName())
                    .append(" (");
            appendColumnList(sql, columns);
            sql.append(") SELECT ");
            for (int i = 0; i < columns.size(); i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append("CAST(v.").append(SqlIdentifiers.quote(columns.get(i).name()))
                        .append(" AS ").append(columns.get(i).duckType()).append(')');
            }
            sql.append(" FROM (VALUES ");
            appendValueRows(sql, size, columns.size());
            sql.append(") AS v(");
            appendColumnList(sql, columns);
            sql.append(')');
            try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
                int index = 1;
                for (int r = 0; r < size; r++) {
                    Map<String, Object> row = rows.get(offset + r);
                    for (TargetTable.TargetColumn column : columns) {
                        bind(statement, index++, row.get(column.name()));
                    }
                }
                statement.executeUpdate();
            }
        }
    }

    private static void appendColumnList(StringBuilder sql, List<TargetTable.TargetColumn> columns) {
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                sql.append(',');
            }
            sql.append(SqlIdentifiers.quote(columns.get(i).name()));
        }
    }

    private static void appendValueRows(StringBuilder sql, int rows, int columns) {
        for (int r = 0; r < rows; r++) {
            if (r > 0) {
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
    }

    // ------------------------------------------------------------------ 无主键表

    /**
     * 无主键表：按前镜像（MySQL 要求 binlog_row_image=FULL，前镜像是整行）找到**一行**，用 rowid 只改这一行。
     *
     * <p>与源库语义一致：两行完全相同时源库删一行，binlog 里就是一个事件；按值 {@code DELETE ... WHERE}
     * 会把两行都删掉。每个事件都要扫一遍目标表（没有索引可用），大表上的大量 UPDATE/DELETE 会慢。</p>
     *
     * @return 定位子查询；values 按顺序收到要绑定的值。前镜像为空（无法定位）时返回 null
     */
    private String locateOneRow(TableMapping mapping, ChangeEvent event, List<Object> values) {
        Map<String, Object> before = mapping.mapRow(event.before(), false);
        if (before.isEmpty()) {
            return null;
        }
        StringBuilder where = new StringBuilder();
        for (Map.Entry<String, Object> entry : before.entrySet()) {
            TargetTable.TargetColumn column = mapping.target().target(entry.getKey());
            if (column == null) {
                continue;
            }
            if (!where.isEmpty()) {
                where.append(" AND ");
            }
            where.append(SqlIdentifiers.quote(column.name())).append(" IS NOT DISTINCT FROM CAST(? AS ")
                    .append(column.duckType()).append(')');
            values.add(entry.getValue());
        }
        if (where.isEmpty()) {
            return null;
        }
        return "(SELECT rowid FROM " + mapping.target().qualifiedName() + " WHERE " + where + " LIMIT 1)";
    }

    private long deleteOneRowWithoutKey(Connection connection, TableMapping mapping, ChangeEvent event)
            throws SQLException {
        List<Object> values = new ArrayList<>();
        String locate = locateOneRow(mapping, event, values);
        if (locate == null) {
            logger.warn("[DBSYNCER][{}] skip DELETE for {}: no primary key and no before image",
                    mapping.jobName(), mapping.display());
            return 0;
        }
        try (PreparedStatement statement = connection.prepareStatement("DELETE FROM "
                + mapping.target().qualifiedName() + " WHERE rowid = " + locate)) {
            for (int i = 0; i < values.size(); i++) {
                bind(statement, i + 1, values.get(i));
            }
            int deleted = statement.executeUpdate();
            if (deleted == 0) {
                missingRow(mapping, "DELETE", "its before image (no primary key)");
            }
            return deleted;
        }
    }

    private long updateOneRowWithoutKey(Connection connection, TableMapping mapping, ChangeEvent event)
            throws SQLException {
        List<Object> locateValues = new ArrayList<>();
        String locate = locateOneRow(mapping, event, locateValues);
        if (locate == null) {
            logger.warn("[DBSYNCER][{}] skip UPDATE for {}: no primary key and no before image",
                    mapping.jobName(), mapping.display());
            return 0;
        }
        Map<String, Object> after = mapping.mapRow(event.after(), false);
        List<String> assignments = new ArrayList<>();
        List<Object> values = new ArrayList<>();
        for (Map.Entry<String, Object> entry : after.entrySet()) {
            TargetTable.TargetColumn column = mapping.target().target(entry.getKey());
            if (column == null) {
                continue;
            }
            assignments.add(SqlIdentifiers.quote(column.name()) + " = CAST(? AS " + column.duckType() + ")");
            values.add(entry.getValue());
        }
        if (assignments.isEmpty()) {
            return 0;
        }
        values.addAll(locateValues);
        int updated;
        try (PreparedStatement statement = connection.prepareStatement("UPDATE " + mapping.target().qualifiedName()
                + " SET " + String.join(", ", assignments) + " WHERE rowid = " + locate)) {
            for (int i = 0; i < values.size(); i++) {
                bind(statement, i + 1, values.get(i));
            }
            updated = statement.executeUpdate();
        }
        if (updated == 0) {
            missingRow(mapping, "UPDATE", "its before image (no primary key)");
            // 与有主键时的 upsert 一致：目标里没有这一行（快照没覆盖等）时补插更新后的行。
            logger.warn("[DBSYNCER][{}] UPDATE found no matching row in {} (no primary key); inserting the new row",
                    mapping.jobName(), mapping.display());
            insertRows(connection, mapping, List.of(mapping.mapRow(event.after(), true)), "INSERT INTO ");
            return 1;
        }
        return updated;
    }

    private void appendPkWhere(StringBuilder sql, TableMapping mapping) {
        for (int i = 0; i < mapping.target().primaryKey.size(); i++) {
            if (i > 0) {
                sql.append(" AND ");
            }
            String pk = mapping.target().primaryKey.get(i);
            sql.append(SqlIdentifiers.quote(pk)).append(" = CAST(? AS ")
                    .append(mapping.target().target(pk).duckType()).append(')');
        }
    }

    private List<Map<String, Object>> deduplicate(TableMapping mapping, List<Map<String, Object>> rows) {
        if (!mapping.hasPrimaryKey() || rows.size() <= 1) {
            return rows;
        }
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            List<String> key = new ArrayList<>();
            for (String pk : mapping.target().primaryKey) {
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
            return Arrays.toString(bytes);
        }
        return value.toString();
    }

    private static void bind(PreparedStatement statement, int index, Object value) throws SQLException {
        switch (value) {
            case null -> statement.setNull(index, Types.NULL);
            case Timestamp timestamp -> statement.setTimestamp(index, timestamp);
            case java.time.LocalDateTime dateTime -> statement.setTimestamp(index, Timestamp.valueOf(dateTime));
            case java.time.LocalDate date -> statement.setDate(index, java.sql.Date.valueOf(date));
            // java.sql.Time 只到秒：按文本绑定保留小数秒，由目标列类型转换
            case java.time.LocalTime time -> statement.setString(index, time.toString());
            // 直接按带偏移的值绑定：先转 Timestamp 会按 JVM 时区取墙钟，再被 DuckDB 按会话时区解释。
            case java.time.OffsetDateTime offsetDateTime -> statement.setObject(index, offsetDateTime);
            case java.util.Date date -> statement.setTimestamp(index, new Timestamp(date.getTime()));
            case byte[] bytes -> statement.setBytes(index, bytes);
            case BigInteger bigInteger -> statement.setBigDecimal(index, new BigDecimal(bigInteger));
            // DuckDB JDBC 绑定超过 38 位的 BigDecimal 会静默变成 NULL：按文本绑定，
            // 目标列放不下时由 CAST 报错（而不是丢值）。
            case BigDecimal decimal when decimal.precision() > 38 -> statement.setString(index, decimal.toPlainString());
            case Temporal temporal -> statement.setObject(index, temporal);
            case Boolean bool -> statement.setBoolean(index, bool);
            case Number number -> statement.setObject(index, number);
            default -> statement.setString(index, value.toString());
        }
    }

    // ------------------------------------------------------------------ 快照

    /** @return true 表示需要执行快照；false 表示 skipIfExists 命中、已直接标记完成。 */
    public boolean beginSnapshot(TableMapping mapping, SyncConfig.SnapshotMode mode) throws SQLException {
        return target.call(() -> {
            Connection connection = target.connection();
            boolean exists = DuckDbDdlGenerator.tableExists(connection, mapping.target().catalog,
                    mapping.target().schema, mapping.target().table);
            if (exists && mode == SyncConfig.SnapshotMode.SKIP_IF_EXISTS
                    && DuckDbDdlGenerator.tableHasRows(connection, mapping.target())) {
                stateStore.upsertTableState(connection, mapping.jobName(), mapping.source().schema,
                        mapping.source().table, mapping.target().schema, mapping.target().table,
                        true, 0, null, null);
                return false;
            }
            if (mode == SyncConfig.SnapshotMode.REPLACE) {
                // TRUNCATE + 状态重置同事务：重灌期间 /jobs 不应继续显示上一次的行数，
                // 也不能出现"表已清空但状态还是已完成"。
                boolean previous = connection.getAutoCommit();
                connection.setAutoCommit(false);
                try {
                    DuckDbDdlGenerator.truncate(connection, mapping.target());
                    stateStore.upsertTableState(connection, mapping.jobName(), mapping.source().schema,
                            mapping.source().table, mapping.target().schema, mapping.target().table,
                            false, 0, null, null);
                    connection.commit();
                } catch (Exception e) {
                    try {
                        connection.rollback();
                    } catch (SQLException ignored) {
                    }
                    if (e instanceof SQLException sqlException) {
                        throw sqlException;
                    }
                    throw new SQLException("begin snapshot failed: " + e.getMessage(), e);
                } finally {
                    connection.setAutoCommit(previous);
                }
                return true;
            }
            stateStore.upsertTableState(connection, mapping.jobName(), mapping.source().schema,
                    mapping.source().table, mapping.target().schema, mapping.target().table,
                    false, 0, null, null);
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
            appender.forgetLayouts();
            boolean previous = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                List<Map<String, Object>> targetRows = new ArrayList<>(rows.size());
                for (Map<String, Object> row : rows) {
                    targetRows.add(mapping.mapRow(row, true));
                }
                insertRows(connection, mapping, targetRows, "INSERT INTO ");
                stateStore.upsertTableState(connection, mapping.jobName(), mapping.source().schema,
                        mapping.source().table, mapping.target().schema, mapping.target().table,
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
                stateStore.upsertTableState(connection, mapping.jobName(), mapping.source().schema,
                        mapping.source().table, mapping.target().schema, mapping.target().table,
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
}
