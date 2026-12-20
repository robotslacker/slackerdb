package org.slackerdb.dbsyncer.target;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.dbsyncer.model.ChangeBatch;
import org.slackerdb.dbsyncer.model.ChangeEvent;
import org.slackerdb.dbsyncer.model.SourceTable;
import org.slackerdb.dbsyncer.model.TableMapping;
import org.slackerdb.dbsyncer.model.TargetTable;
import org.slackerdb.dbsyncer.model.TxPosition;
import org.slackerdb.dbsyncer.state.SyncStateStore;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 目标是 DuckLake（集群模式的实例库）：DuckLake 没有主键约束，状态表与目标表不建主键，
 * 整行替换写成按主键 DELETE + INSERT；带快照的作业里没有命中行的 UPDATE/DELETE 让整批失败。
 *
 * <p>内联行数上限设为 1000：这些小批次全部写成内联数据，与集群里小 OLTP 事务的情形相同。</p>
 */
class DuckDbWriterLakeTest {

    @TempDir
    Path dir;

    private Connection connection;
    private DuckDbTarget target;
    private SyncStateStore stateStore;
    private DuckDbWriter writer;
    private TableMapping mapping;
    private TableMapping keyless;

    @BeforeEach
    void setUp() throws Exception {
        connection = DriverManager.getConnection("jdbc:duckdb:");
        try (Statement statement = connection.createStatement()) {
            statement.execute("ATTACH 'ducklake:" + dir.resolve("meta.ducklake") + "' AS lake (DATA_PATH '"
                    + dir.resolve("data") + "/', DATA_INLINING_ROW_LIMIT 1000)");
        }
        stateStore = new SyncStateStore(connection, "lake");
        stateStore.initialize();
        DuckDbHost host = new DuckDbHost() {
            @Override
            public Connection duplicate() throws SQLException {
                return ((org.duckdb.DuckDBConnection) connection).duplicate();
            }

            @Override
            public String catalog() {
                return "lake";
            }
        };
        target = new DuckDbTarget(host, LoggerFactory.getLogger(DuckDbWriterLakeTest.class));
        writer = new DuckDbWriter(target, stateStore, LoggerFactory.getLogger(DuckDbWriterLakeTest.class));

        SourceTable source = new SourceTable("db", "t", "mysql");
        source.columns.add(new SourceTable.SourceColumn("id", "bigint", java.sql.Types.BIGINT, 0, 0));
        source.columns.add(new SourceTable.SourceColumn("name", "varchar", java.sql.Types.VARCHAR, 0, 0));
        source.primaryKey.add("id");
        TargetTable table = new TargetTable("lake", "sync", "t");
        table.add(new TargetTable.TargetColumn("id", "BIGINT", "id", null));
        table.add(new TargetTable.TargetColumn("name", "VARCHAR", "name", null));
        table.primaryKey.add("id");
        mapping = new TableMapping(source, table, "job1");

        SourceTable nopk = new SourceTable("db", "nopk", "mysql");
        nopk.columns.add(new SourceTable.SourceColumn("v", "varchar", java.sql.Types.VARCHAR, 0, 0));
        TargetTable nopkTable = new TargetTable("lake", "sync", "nopk");
        nopkTable.add(new TargetTable.TargetColumn("v", "VARCHAR", "v", null));
        keyless = new TableMapping(nopk, nopkTable, "job1");

        writer.prepare(List.of(mapping, keyless));
    }

    @AfterEach
    void tearDown() {
        target.close();
    }

    @Test
    void stateAndTargetTablesCarryNoPrimaryKey() throws Exception {
        assertTrue(stateStore.lake());
        assertEquals(0, count("SELECT count(*) FROM duckdb_constraints() WHERE database_name = 'lake'"
                + " AND constraint_type IN ('PRIMARY KEY', 'UNIQUE')"));
        // the checkpoint is updated in place: one row per job
        apply(false, 1, ChangeEvent.insert("db", "t", row(1, "a"), 1));
        apply(false, 2, ChangeEvent.insert("db", "t", row(2, "b"), 2));
        assertEquals(1, count("SELECT count(*) FROM lake.sysaux.v$dbsync_checkpoint WHERE job_name = 'job1'"));
        assertEquals(TxPosition.pg(2), stateStore.loadCheckpoint("job1").toPosition());
        stateStore.upsertJob("job1", "h1", "STREAMING", "STREAMING", "mysql", "lake", "sync");
        stateStore.upsertJob("job1", "h2", "STOPPED", "STOPPED", "mysql", "lake", "sync");
        assertEquals(1, count("SELECT count(*) FROM lake.sysaux.v$dbsync_job WHERE job_name = 'job1'"));
        assertEquals("h2", string("SELECT config_hash FROM lake.sysaux.v$dbsync_job WHERE job_name = 'job1'"));
    }

    @Test
    void updatesReplaceTheRowByKey() throws Exception {
        apply(true, 1, ChangeEvent.insert("db", "t", row(1, "a"), 1),
                ChangeEvent.insert("db", "t", row(2, "b"), 1),
                ChangeEvent.insert("db", "t", row(3, "c"), 1));
        // non-key change twice for one key in one batch, a key change, and a delete
        apply(true, 2, ChangeEvent.update("db", "t", row(1, "a"), row(1, "a2"), java.util.Set.of(), 2),
                ChangeEvent.update("db", "t", row(1, "a2"), row(1, "a3"), java.util.Set.of(), 2),
                ChangeEvent.update("db", "t", row(2, "b"), row(20, "b"), java.util.Set.of(), 2),
                ChangeEvent.delete("db", "t", row(3, "c"), 2));
        assertEquals(List.of("1:a3", "20:b"), rows("SELECT id || ':' || name FROM lake.sync.t ORDER BY id"));
    }

    /** PostgreSQL 的事件：主键没变的 UPDATE 不带旧值，DELETE 与改主键的 UPDATE 只带主键列。 */
    @Test
    void postgresEventsWithoutAFullBeforeImage() throws Exception {
        apply(true, 1, ChangeEvent.insert("db", "t", row(1, "a"), 1),
                ChangeEvent.insert("db", "t", row(2, "b"), 1),
                ChangeEvent.insert("db", "t", row(3, "c"), 1),
                ChangeEvent.insert("db", "t", row(5, "e"), 1));
        // 旧代码把没有旧值的 UPDATE 当成从 NULL 主键改过来：两个已有主键 → 删到的行比"应当存在的"多，整批失败
        apply(true, 2, ChangeEvent.update("db", "t", Map.of(), row(1, "a2"), java.util.Set.of(), 2),
                ChangeEvent.update("db", "t", Map.of(), row(1, "a3"), java.util.Set.of(), 2),
                ChangeEvent.update("db", "t", Map.of(), row(5, "e2"), java.util.Set.of(), 2),
                ChangeEvent.insert("db", "t", row(4, "d"), 2),
                ChangeEvent.update("db", "t", Map.of(), row(4, "d2"), java.util.Set.of(), 2),
                ChangeEvent.update("db", "t", row(2, null), row(20, "b"), java.util.Set.of(), 2),
                ChangeEvent.delete("db", "t", row(3, null), 2));
        assertEquals(List.of("1:a3", "4:d2", "5:e2", "20:b"),
                rows("SELECT id || ':' || name FROM lake.sync.t ORDER BY id"));
        assertEquals(TxPosition.pg(2), stateStore.loadCheckpoint("job1").toPosition());
        // 目标里没有的主键：没有旧值的 UPDATE 照样发现缺行
        assertThrows(DuckDbWriter.MissingRowException.class,
                () -> apply(true, 3, ChangeEvent.update("db", "t", Map.of(), row(9, "y"), java.util.Set.of(), 3)));
    }

    /** 缺列的 UPDATE（PG 未变化的 TOAST）不归并；改主键时按旧主键找行，未下发的列保留。 */
    @Test
    void postgresUpdatesWithUnchangedToastColumns() throws Exception {
        apply(true, 1, ChangeEvent.insert("db", "t", row(1, "big1"), 1),
                ChangeEvent.insert("db", "t", row(2, "big2"), 1));
        Map<String, Object> onlyKey = new LinkedHashMap<>();
        onlyKey.put("id", 1L);
        Map<String, Object> moved = new LinkedHashMap<>();
        moved.put("id", 10L);
        Map<String, Object> same = new LinkedHashMap<>();
        same.put("id", 2L);
        // 同一批：插入、改主键（缺 name）、不改主键（缺 name）、改刚移过去的那一行
        apply(true, 2, ChangeEvent.insert("db", "t", row(3, "c"), 2),
                ChangeEvent.update("db", "t", onlyKey, moved, java.util.Set.of("name"), 2),
                ChangeEvent.update("db", "t", Map.of(), same, java.util.Set.of("name"), 2),
                ChangeEvent.update("db", "t", Map.of(), row(3, "c2"), java.util.Set.of(), 2));
        assertEquals(List.of("2:big2", "3:c2", "10:big1"), rows("SELECT id || ':' || name FROM lake.sync.t ORDER BY id"));
        assertEquals(TxPosition.pg(2), stateStore.loadCheckpoint("job1").toPosition());
    }

    /** 一批里多个缺列的 UPDATE：缺的列在 flush 时一次从目标里读出，链式更新、改主键、本批插入的行都对。 */
    @Test
    void unchangedToastColumnsAreReadOncePerBatch() throws Exception {
        apply(true, 1, ChangeEvent.insert("db", "t", row(1, "big1"), 1),
                ChangeEvent.insert("db", "t", row(2, "big2"), 1),
                ChangeEvent.insert("db", "t", row(3, "big3"), 1),
                ChangeEvent.insert("db", "t", row(4, "big4"), 1));
        java.util.Set<String> name = java.util.Set.of("name");
        apply(true, 2,
                // 1：缺列更新两次
                ChangeEvent.update("db", "t", Map.of(), key(1), name, 2),
                ChangeEvent.update("db", "t", Map.of(), key(1), name, 2),
                // 2 -> 20（缺列），再更新 20（缺列），再 20 -> 21（缺列）
                ChangeEvent.update("db", "t", key(2), key(20), name, 2),
                ChangeEvent.update("db", "t", Map.of(), key(20), name, 2),
                ChangeEvent.update("db", "t", key(20), key(21), name, 2),
                // 3：先整行更新，再缺列更新（取本批的值，不读目标）
                ChangeEvent.update("db", "t", Map.of(), row(3, "new3"), java.util.Set.of(), 2),
                ChangeEvent.update("db", "t", Map.of(), key(3), name, 2),
                // 5：本批插入后缺列更新
                ChangeEvent.insert("db", "t", row(5, "big5"), 2),
                ChangeEvent.update("db", "t", Map.of(), key(5), name, 2),
                // 4：缺列更新后删除
                ChangeEvent.update("db", "t", Map.of(), key(4), name, 2),
                ChangeEvent.delete("db", "t", key(4), 2));
        assertEquals(List.of("1:big1", "3:new3", "5:big5", "21:big2"),
                rows("SELECT id || ':' || name FROM lake.sync.t ORDER BY id"));
        assertEquals(TxPosition.pg(2), stateStore.loadCheckpoint("job1").toPosition());
        // 目标里没有的行：带快照的作业整批失败
        assertThrows(DuckDbWriter.MissingRowException.class,
                () -> apply(true, 3, ChangeEvent.update("db", "t", Map.of(), key(9), name, 3)));
        assertEquals(List.of("1:big1", "3:new3", "5:big5", "21:big2"),
                rows("SELECT id || ':' || name FROM lake.sync.t ORDER BY id"));
    }

    private static Map<String, Object> key(long id) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        return row;
    }

    @Test
    void aMissingRowFailsASnapshottedBatchAndLeavesTheCheckpoint() throws Exception {
        apply(true, 1, ChangeEvent.insert("db", "t", row(1, "a"), 1));

        assertThrows(DuckDbWriter.MissingRowException.class,
                () -> apply(true, 2, ChangeEvent.insert("db", "t", row(5, "e"), 2),
                        ChangeEvent.delete("db", "t", row(9, "x"), 2)));
        assertThrows(DuckDbWriter.MissingRowException.class,
                () -> apply(true, 2, ChangeEvent.update("db", "t", row(9, "x"), row(9, "y"), java.util.Set.of(), 2)));
        assertThrows(DuckDbWriter.MissingRowException.class,
                () -> apply(true, 2, ChangeEvent.update("db", "t", row(9, "x"), row(10, "y"), java.util.Set.of(), 2)));
        assertThrows(DuckDbWriter.MissingRowException.class,
                () -> apply(true, 2, ChangeEvent.delete("db", "nopk", Map.of("v", "x"), 2)));
        // all rolled back: the insert of 5 is gone and the checkpoint stays at 1
        assertEquals(List.of("1:a"), rows("SELECT id || ':' || name FROM lake.sync.t ORDER BY id"));
        assertEquals(TxPosition.pg(1), stateStore.loadCheckpoint("job1").toPosition());

        // a CDC-only job (no snapshot) may lack history: the old upsert behaviour stays
        apply(false, 3, ChangeEvent.delete("db", "t", row(9, "x"), 3),
                ChangeEvent.update("db", "t", row(8, "x"), row(8, "y"), java.util.Set.of(), 3));
        assertEquals(List.of("1:a", "8:y"), rows("SELECT id || ':' || name FROM lake.sync.t ORDER BY id"));
        assertEquals(TxPosition.pg(3), stateStore.loadCheckpoint("job1").toPosition());
    }

    /** Appender 直接追加到 DuckLake 表（内联开着）。 */
    @Test
    void insertsAreAppendedToTheLake() throws Exception {
        apply(true, 1, ChangeEvent.insert("db", "t", row(1, "a"), 1), ChangeEvent.insert("db", "t", row(2, "b"), 1));
        assertTrue(writer.appender().count(TargetAppender.Path.DIRECT) > 0);
        assertEquals(0, writer.appender().count(TargetAppender.Path.STATEMENT));
        assertEquals(List.of("1:a", "2:b"), rows("SELECT id || ':' || name FROM lake.sync.t ORDER BY id"));
    }

    /** 文本主键要 CAST：经临时表追加，与同一事务里对 DuckLake 的 DELETE 一起提交。 */
    @Test
    void stagedRowsCommitWithTheLakeDelete() throws Exception {
        apply(true, 1, ChangeEvent.insert("db", "t", textRow("1", "a"), 1));
        apply(true, 2, ChangeEvent.update("db", "t", textRow("1", "a"), textRow("1", "b"), java.util.Set.of(), 2),
                ChangeEvent.insert("db", "t", textRow("2", "c"), 2));
        assertEquals(0, writer.appender().count(TargetAppender.Path.DIRECT));
        assertEquals(2, writer.appender().count(TargetAppender.Path.STAGED));
        assertEquals(List.of("1:b", "2:c"), rows("SELECT id || ':' || name FROM lake.sync.t ORDER BY id"));
        assertEquals(TxPosition.pg(2), stateStore.loadCheckpoint("job1").toPosition());
    }

    /** 只追加的作业：INSERT 不按主键归并、不先 DELETE（同一个主键再来一次就是两行），直接追加。 */
    @Test
    void appendOnlyJobsAppendWithoutTheKeyCheck() throws Exception {
        mapping = new TableMapping(mapping.source(), mapping.target(), "job1", true);
        apply(true, 1, ChangeEvent.insert("db", "t", row(1, "a"), 1), ChangeEvent.insert("db", "t", row(2, "b"), 1));
        apply(true, 2, ChangeEvent.insert("db", "t", row(1, "again"), 2));
        assertEquals(2, writer.appender().count(TargetAppender.Path.DIRECT));
        assertEquals(List.of("1:a", "1:again", "2:b"),
                rows("SELECT id || ':' || name FROM lake.sync.t ORDER BY id, name"));
    }

    /** 只追加的作业来了 UPDATE/DELETE：整批回滚，检查点不动。 */
    @Test
    void appendOnlyJobsRejectUpdatesAndDeletes() throws Exception {
        mapping = new TableMapping(mapping.source(), mapping.target(), "job1", true);
        apply(true, 1, ChangeEvent.insert("db", "t", row(1, "a"), 1));
        DuckDbWriter.AppendOnlyViolationException update = assertThrows(
                DuckDbWriter.AppendOnlyViolationException.class,
                () -> apply(true, 2, ChangeEvent.insert("db", "t", row(2, "b"), 2),
                        ChangeEvent.update("db", "t", row(1, "a"), row(1, "a2"), java.util.Set.of(), 2)));
        assertTrue(update.getMessage().contains("UPDATE on db.t"), update.getMessage());
        assertThrows(DuckDbWriter.AppendOnlyViolationException.class,
                () -> apply(true, 2, ChangeEvent.delete("db", "t", row(1, "a"), 2)));
        assertEquals(List.of("1:a"), rows("SELECT id || ':' || name FROM lake.sync.t ORDER BY id"));
        assertEquals(TxPosition.pg(1), stateStore.loadCheckpoint("job1").toPosition());
    }

    private static Map<String, Object> textRow(String id, String name) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("name", name);
        return row;
    }

    private void apply(boolean snapshotted, long position, ChangeEvent... events) throws SQLException {
        Map<String, TableMapping> byKey = new LinkedHashMap<>();
        byKey.put(mapping.sourceKey(), mapping);
        byKey.put(keyless.sourceKey(), keyless);
        writer.apply("job1", new ChangeBatch(List.of(events), TxPosition.pg(position)), byKey,
                Integer.MAX_VALUE, snapshotted);
    }

    private static Map<String, Object> row(long id, String name) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("name", name);
        return row;
    }

    private long count(String sql) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private String string(String sql) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private List<String> rows(String sql) throws SQLException {
        List<String> result = new ArrayList<>();
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                result.add(rs.getString(1));
            }
        }
        return result;
    }
}
