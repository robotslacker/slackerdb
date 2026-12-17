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
