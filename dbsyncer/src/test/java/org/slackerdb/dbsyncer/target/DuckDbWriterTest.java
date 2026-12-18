package org.slackerdb.dbsyncer.target;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slackerdb.dbsyncer.config.SyncConfig;
import org.slackerdb.dbsyncer.model.ChangeBatch;
import org.slackerdb.dbsyncer.model.ChangeEvent;
import org.slackerdb.dbsyncer.model.TxPosition;
import org.slackerdb.dbsyncer.model.SourceTable;
import org.slackerdb.dbsyncer.model.TableMapping;
import org.slackerdb.dbsyncer.model.TargetTable;
import org.slackerdb.dbsyncer.state.SyncStateStore;
import org.slf4j.LoggerFactory;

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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DuckDbWriterTest {

    private Connection connection;
    private DuckDbTarget target;
    private SyncStateStore stateStore;
    private DuckDbWriter writer;
    private TableMapping mapping;

    @BeforeEach
    void setUp() throws Exception {
        connection = DriverManager.getConnection("jdbc:duckdb:");
        SyncStateStore state = new SyncStateStore(connection, "memory");
        state.initialize();
        this.stateStore = state;

        DuckDbHost host = new DuckDbHost() {
            @Override
            public Connection duplicate() {
                return connection;
            }

            @Override
            public String catalog() {
                return "memory";
            }
        };
        this.target = new DuckDbTarget(host, LoggerFactory.getLogger(DuckDbWriterTest.class));
        this.writer = new DuckDbWriter(target, stateStore,
                LoggerFactory.getLogger(DuckDbWriterTest.class));

        SourceTable source = new SourceTable("public", "t", "postgres");
        source.columns.add(new SourceTable.SourceColumn("id", "int8", java.sql.Types.BIGINT, 0, 0));
        source.columns.add(new SourceTable.SourceColumn("name", "text", java.sql.Types.VARCHAR, 0, 0));
        source.columns.add(new SourceTable.SourceColumn("note", "text", java.sql.Types.VARCHAR, 0, 0));
        source.primaryKey.add("id");

        TargetTable targetTable = new TargetTable("memory", "sync", "t");
        targetTable.add(new TargetTable.TargetColumn("id", "BIGINT", "id", null));
        targetTable.add(new TargetTable.TargetColumn("name", "VARCHAR", "name", null));
        targetTable.add(new TargetTable.TargetColumn("note", "VARCHAR", "note", null));
        targetTable.primaryKey.add("id");
        this.mapping = new TableMapping(source, targetTable, "job1");
        writer.prepare(List.of(mapping));
    }

    @AfterEach
    void tearDown() throws Exception {
        target.close();
    }

    /**
     * 时间值的绑定不能依赖 JVM 时区：OffsetDateTime 是绝对时刻，LocalDateTime/LocalDate 是墙钟值。
     * 曾经 OffsetDateTime 先转 Timestamp 再绑定，结果随 JVM 时区漂移（MySQL 类型矩阵 T3）。
     */
    @Test
    void temporalValuesDoNotDependOnTheJvmTimeZone() throws Exception {
        java.util.TimeZone original = java.util.TimeZone.getDefault();
        try {
            for (String zone : List.of("America/Vancouver", "Asia/Shanghai", "UTC")) {
                java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(zone));
                String table = "tz_" + zone.replace('/', '_').toLowerCase(java.util.Locale.ROOT);
                SourceTable source = new SourceTable("public", table, "postgres");
                source.columns.add(new SourceTable.SourceColumn("id", "int8", java.sql.Types.BIGINT, 0, 0));
                source.primaryKey.add("id");
                TargetTable targetTable = new TargetTable("memory", "sync", table);
                targetTable.add(new TargetTable.TargetColumn("id", "BIGINT", "id", null));
                targetTable.add(new TargetTable.TargetColumn("ts", "TIMESTAMP WITH TIME ZONE", "ts", null));
                targetTable.add(new TargetTable.TargetColumn("dt", "TIMESTAMP", "dt", null));
                targetTable.add(new TargetTable.TargetColumn("d", "DATE", "d", null));
                targetTable.primaryKey.add("id");
                TableMapping temporal = new TableMapping(source, targetTable, "job1");
                writer.prepare(List.of(temporal));

                Map<String, Object> values = new LinkedHashMap<>();
                values.put("id", 1L);
                values.put("ts", java.time.OffsetDateTime.parse("2024-06-01T04:34:56.123456Z"));
                values.put("dt", java.time.LocalDateTime.parse("2024-06-01T12:34:56.123456"));
                values.put("d", java.time.LocalDate.parse("1000-01-01"));
                Map<String, TableMapping> byKey = new LinkedHashMap<>();
                byKey.put(temporal.sourceKey(), temporal);
                writer.apply("job1", new ChangeBatch(List.of(ChangeEvent.insert("public", table, values, 1)),
                        TxPosition.pg(1)), byKey, Integer.MAX_VALUE);

                try (Statement statement = connection.createStatement();
                     ResultSet rs = statement.executeQuery("SELECT epoch_us(ts), CAST(dt AS VARCHAR),"
                             + " CAST(d AS VARCHAR) FROM \"memory\".\"sync\".\"" + table + "\"")) {
                    assertTrue(rs.next());
                    assertEquals(java.time.Instant.parse("2024-06-01T04:34:56.123456Z").getEpochSecond() * 1_000_000L
                            + 123_456L, rs.getLong(1), zone + " TIMESTAMPTZ");
                    assertEquals("2024-06-01 12:34:56.123456", rs.getString(2), zone + " TIMESTAMP");
                    assertEquals("1000-01-01", rs.getString(3), zone + " DATE");
                }
            }
        } finally {
            java.util.TimeZone.setDefault(original);
        }
    }

    @Test
    void snapshotResetsTableState() throws Exception {
        assertTrue(writer.beginSnapshot(mapping, SyncConfig.SnapshotMode.REPLACE));
        SyncStateStore.TableState during = stateStore.loadTableStates("job1").get("public.t");
        assertNotNull(during, "beginSnapshot 必须重置表状态");
        assertFalse(during.snapshotDone, "重灌开始后应标记为未完成");
        assertEquals(0, during.snapshotRows, "重灌开始后行数应清零");

        writer.snapshotChunk(mapping, List.of(row(1, "a"), row(2, "b")), 2);
        writer.finishSnapshot(mapping, 2);

        SyncStateStore.TableState done = stateStore.loadTableStates("job1").get("public.t");
        assertTrue(done.snapshotDone);
        assertEquals(2, done.snapshotRows);
        assertEquals(2, count());
    }

    @Test
    void appliesInsertUpdateDeleteInOneTransaction() throws Exception {
        writer.apply("job1", batch(ChangeEvent.insert("public", "t", row(1, "a"), 1), 1), byKey(),
                Integer.MAX_VALUE);
        assertEquals("a", value(1, "name"));

        writer.apply("job1", batch(ChangeEvent.update("public", "t", row(1, "a"), row(1, "b"),
                java.util.Set.of(), 2), 2), byKey(), Integer.MAX_VALUE);
        assertEquals("b", value(1, "name"));

        writer.apply("job1", batch(ChangeEvent.delete("public", "t", row(1, "b"), 3), 3), byKey(),
                Integer.MAX_VALUE);
        assertEquals(null, value(1, "name"));
        assertEquals(0, count());

        SyncStateStore.Checkpoint checkpoint = stateStore.loadCheckpoint("job1");
        assertNotNull(checkpoint);
        assertEquals(TxPosition.pg(3).lsn, checkpoint.lsn);
    }

    @Test
    void snapshotWritesChunksAndMarksDone() throws Exception {
        writer.beginSnapshot(mapping, SyncConfig.SnapshotMode.REPLACE);
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(sourceRow(10, "x"));
        rows.add(sourceRow(11, "y"));
        writer.snapshotChunk(mapping, rows, 2);
        writer.finishSnapshot(mapping, 2);

        assertEquals(2, count());
        Map<String, SyncStateStore.TableState> states = stateStore.loadTableStates("job1");
        assertNotNull(states.get("public.t"));
        assertTrue(states.get("public.t").snapshotDone);
    }

    @Test
    void insertIsAppendAndDuplicateKeyFailsTheBatch() throws Exception {
        List<ChangeEvent> events = new ArrayList<>();
        events.add(ChangeEvent.insert("public", "t", row(1, "old"), 1));
        events.add(ChangeEvent.insert("public", "t", row(1, "new"), 2));
        // INSERT 一律 append，不做冲突检查：同一段里出现同主键会整批失败（不会静默覆盖）。
        assertThrows(SQLException.class, () -> writer.apply("job1",
                new ChangeBatch(events, TxPosition.pg(2)), byKey(), Integer.MAX_VALUE));
        assertEquals(0, count());
        assertNull(stateStore.loadCheckpoint("job1"));
    }

    @Test
    void splitsLargeTransactionsByMaxRows() throws Exception {
        List<ChangeEvent> events = new ArrayList<>();
        for (int i = 10; i < 15; i++) {
            events.add(ChangeEvent.insert("public", "t", row(i, "n" + i), 100 + i));
        }
        long applied = writer.apply("job1", new ChangeBatch(events, TxPosition.pg(200)),
                byKey(), 2);
        assertEquals(5, applied);
        assertEquals(5, count());
        assertEquals(200, stateStore.loadCheckpoint("job1").lsn);
    }

    @Test
    void failedChunkRollsBackWholeBatchWithoutAdvancingCheckpoint() throws Exception {
        writer.apply("job1", batch(ChangeEvent.insert("public", "t", row(0, "base"), 1), 1), byKey(),
                Integer.MAX_VALUE);
        List<ChangeEvent> events = new ArrayList<>();
        events.add(ChangeEvent.insert("public", "t", row(1, "ok"), 2));
        events.add(ChangeEvent.insert("public", "t", Map.of("id", "bad", "name", "bad"), 3));
        assertThrows(SQLException.class, () -> writer.apply("job1",
                new ChangeBatch(events, TxPosition.pg(2)), byKey(), 1));
        assertEquals(1, count());
        assertEquals(1, stateStore.loadCheckpoint("job1").lsn);
    }

    @Test
    void updateKeepsColumnsThatAreMissingFromTheEvent() throws Exception {
        writer.apply("job1", batch(ChangeEvent.insert("public", "t", row(1, "keep-me"), 1), 1),
                byKey(), Integer.MAX_VALUE);

        // PG 的未变化 TOAST 列不会出现在 after 里，只出现在 missingColumns 中。
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("id", 1L);
        after.put("note", "changed");
        ChangeEvent update = ChangeEvent.update("public", "t", row(1, "keep-me"), after,
                java.util.Set.of("name"), 2);
        writer.apply("job1", batch(update, 2), byKey(), Integer.MAX_VALUE);

        assertEquals("keep-me", value(1, "name"));
        assertEquals("changed", value(1, "note"));
        assertEquals(1, count());
    }

    /** PG 改主键时新行沿用旧的 TOAST 指针：大字段同样不下发，要从旧行带到新主键上。 */
    @Test
    void keyChangeKeepsColumnsThatAreMissingFromTheEvent() throws Exception {
        writer.apply("job1", batch(ChangeEvent.insert("public", "t", row(1, "keep-me"), 1), 1),
                byKey(), Integer.MAX_VALUE);
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("id", 1L);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("id", 2L);
        after.put("note", "moved");
        writer.apply("job1", batch(ChangeEvent.update("public", "t", before, after, java.util.Set.of("name"), 2), 2),
                byKey(), Integer.MAX_VALUE);

        assertEquals(1, count());
        assertEquals("keep-me", value(2, "name"));
        assertEquals("moved", value(2, "note"));
    }

    @Test
    void updateWithMissingColumnsInsertsWhenTargetRowIsAbsent() throws Exception {
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("id", 99L);
        after.put("note", "new");
        ChangeEvent update = ChangeEvent.update("public", "t", Map.of(), after,
                java.util.Set.of("name"), 1);
        writer.apply("job1", batch(update, 1), byKey(), Integer.MAX_VALUE);

        assertEquals(1, count());
        assertEquals(null, value(99, "name"));
        assertEquals("new", value(99, "note"));
    }

    @Test
    @Timeout(30)
    void ddlInsideTransactionRunsInlineAndCommitsCheckpoint() throws Exception {
        // MySQL DDL 在单写线程的 DuckDB 事务里执行；期间再调用 prepare() 必须就地执行，
        // 而不是再次提交到同一个单线程执行器（那会自锁）。
        TableMapping other = mappingFor("u");
        writer.applyDdlTransaction("job1", TxPosition.pg(7), () -> writer.prepare(List.of(other)));

        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT count(*) FROM information_schema.tables WHERE table_name='u'")) {
            rs.next();
            assertEquals(1, rs.getInt(1));
        }
        assertEquals(7, stateStore.loadCheckpoint("job1").lsn);
    }

    /** 无主键表：按前镜像定位一行；两行完全相同时只动一行（与源库一致），NULL 与浮点列也能匹配。 */
    @Test
    void tablesWithoutPrimaryKeyUpdateAndDeleteOneMatchingRow() throws Exception {
        SourceTable source = new SourceTable("db", "nopk", "mysql");
        TargetTable targetTable = new TargetTable("memory", "sync", "nopk");
        for (String[] column : new String[][]{{"k", "INTEGER"}, {"v", "VARCHAR"}, {"f", "DOUBLE"}}) {
            source.columns.add(new SourceTable.SourceColumn(column[0], column[1], java.sql.Types.OTHER, 0, 0));
            targetTable.add(new TargetTable.TargetColumn(column[0], column[1], column[0], null));
        }
        TableMapping noPk = new TableMapping(source, targetTable, "job1");
        writer.prepare(List.of(noPk));
        Map<String, TableMapping> byKey = new LinkedHashMap<>();
        byKey.put(noPk.sourceKey(), noPk);

        List<ChangeEvent> events = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            events.add(ChangeEvent.insert("db", "nopk", nopkRow(1, "dup", 0.1), 1));
        }
        events.add(ChangeEvent.insert("db", "nopk", nopkRow(2, null, 2.5), 1));
        events.add(ChangeEvent.insert("db", "nopk", nopkRow(3, "x", 3.0), 1));
        writer.apply("job1", new ChangeBatch(events, TxPosition.mysql("binlog.000001", 10)), byKey, Integer.MAX_VALUE);

        writer.apply("job1", new ChangeBatch(List.of(
                ChangeEvent.delete("db", "nopk", nopkRow(1, "dup", 0.1), 2),
                ChangeEvent.update("db", "nopk", nopkRow(2, null, 2.5), nopkRow(2, "filled", 2.5),
                        java.util.Set.of(), 2),
                ChangeEvent.delete("db", "nopk", nopkRow(9, "absent", 0.0), 2)),
                TxPosition.mysql("binlog.000001", 20)), byKey, Integer.MAX_VALUE);

        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT string_agg(concat_ws('|', k, coalesce(v, 'null'), f), ';'"
                     + " ORDER BY k) FROM \"memory\".\"sync\".\"nopk\"")) {
            assertTrue(rs.next());
            assertEquals("1|dup|0.1;2|filled|2.5;3|x|3.0", rs.getString(1));
        }
    }

    private static Map<String, Object> nopkRow(int k, String v, double f) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("k", k);
        row.put("v", v);
        row.put("f", f);
        return row;
    }

    /** DuckDB JDBC 绑定超过 38 位的 BigDecimal 会静默变成 NULL：必须按文本绑定，放不下时报错而不是丢值。 */
    @Test
    void decimalsWiderThanDuckDbAreNeverSilentlyNulled() throws Exception {
        SourceTable source = new SourceTable("db", "wide", "mysql");
        TargetTable targetTable = new TargetTable("memory", "sync", "wide");
        source.columns.add(new SourceTable.SourceColumn("id", "INTEGER", java.sql.Types.OTHER, 0, 0));
        source.columns.add(new SourceTable.SourceColumn("text", "VARCHAR", java.sql.Types.OTHER, 0, 0));
        source.columns.add(new SourceTable.SourceColumn("narrow", "DECIMAL", java.sql.Types.OTHER, 38, 0));
        targetTable.add(new TargetTable.TargetColumn("id", "INTEGER", "id", null));
        targetTable.add(new TargetTable.TargetColumn("text", "VARCHAR", "text", null));
        targetTable.add(new TargetTable.TargetColumn("narrow", "DECIMAL(38,0)", "narrow", null));
        TableMapping wide = new TableMapping(source, targetTable, "job1");
        writer.prepare(List.of(wide));
        Map<String, TableMapping> byKey = new LinkedHashMap<>();
        byKey.put(wide.sourceKey(), wide);
        java.math.BigDecimal big = new java.math.BigDecimal("12345678901234567890123456789012345678901.5");

        Map<String, Object> fits = new LinkedHashMap<>();
        fits.put("id", 1);
        fits.put("text", big);
        fits.put("narrow", java.math.BigDecimal.ONE);
        writer.apply("job1", new ChangeBatch(List.of(ChangeEvent.insert("db", "wide", fits, 1)),
                TxPosition.mysql("binlog.000001", 10)), byKey, Integer.MAX_VALUE);
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT text FROM \"memory\".\"sync\".\"wide\"")) {
            assertTrue(rs.next());
            assertEquals(big.toPlainString(), rs.getString(1));
        }

        Map<String, Object> overflow = new LinkedHashMap<>(fits);
        overflow.put("id", 2);
        overflow.put("narrow", big);
        assertThrows(SQLException.class, () -> writer.apply("job1", new ChangeBatch(List.of(
                ChangeEvent.insert("db", "wide", overflow, 2)), TxPosition.mysql("binlog.000001", 20)), byKey,
                Integer.MAX_VALUE));
    }

    private ChangeBatch batch(ChangeEvent event, long lsn) {
        return new ChangeBatch(List.of(event), TxPosition.pg(lsn));
    }

    private Map<String, TableMapping> byKey() {
        Map<String, TableMapping> result = new LinkedHashMap<>();
        result.put("public.t", mapping);
        return result;
    }

    private static TableMapping mappingFor(String table) {
        SourceTable source = new SourceTable("public", table, "postgres");
        source.columns.add(new SourceTable.SourceColumn("id", "int8", java.sql.Types.BIGINT, 0, 0));
        source.primaryKey.add("id");
        TargetTable targetTable = new TargetTable("memory", "sync", table);
        targetTable.add(new TargetTable.TargetColumn("id", "BIGINT", "id", null));
        targetTable.primaryKey.add("id");
        return new TableMapping(source, targetTable, "job1");
    }

    private static Map<String, Object> row(long id, String name) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("name", name);
        return row;
    }

    private static Map<String, Object> sourceRow(long id, String name) {
        return row(id, name);
    }

    private Object value(long id, String column) throws Exception {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT " + column + " FROM \"memory\".\"sync\".\"t\" WHERE id=" + id)) {
            return rs.next() ? rs.getObject(1) : null;
        }
    }

    private int count() throws Exception {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT count(*) FROM \"memory\".\"sync\".\"t\"")) {
            rs.next();
            return rs.getInt(1);
        }
    }
}
