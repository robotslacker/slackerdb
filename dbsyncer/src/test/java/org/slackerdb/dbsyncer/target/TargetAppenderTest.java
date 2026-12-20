package org.slackerdb.dbsyncer.target;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slackerdb.dbsyncer.model.ChangeBatch;
import org.slackerdb.dbsyncer.model.ChangeEvent;
import org.slackerdb.dbsyncer.model.SourceTable;
import org.slackerdb.dbsyncer.model.TableMapping;
import org.slackerdb.dbsyncer.model.TargetTable;
import org.slackerdb.dbsyncer.model.TxPosition;
import org.slackerdb.dbsyncer.state.SyncStateStore;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 行经 Appender 写入：直接追加、经临时表追加、退回 VALUES 语句三条路，写进去的值都与原来按参数 CAST 的一样。
 */
class TargetAppenderTest {

    private Connection connection;
    private DuckDbTarget target;
    private DuckDbWriter writer;

    @BeforeEach
    void setUp() throws Exception {
        connection = DriverManager.getConnection("jdbc:duckdb:");
        SyncStateStore stateStore = new SyncStateStore(connection, "memory");
        stateStore.initialize();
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
        target = new DuckDbTarget(host, LoggerFactory.getLogger(TargetAppenderTest.class));
        writer = new DuckDbWriter(target, stateStore, LoggerFactory.getLogger(TargetAppenderTest.class));
    }

    @AfterEach
    void tearDown() {
        target.close();
    }

    /** MySQL 的规范值正好是列的类型：直接追加到目标表。 */
    @Test
    void canonicalValuesAreAppendedStraightIntoTheTable() throws Exception {
        TableMapping mapping = mapping("typed", "id BIGINT", "i INTEGER", "s SMALLINT", "b BOOLEAN", "f FLOAT",
                "d DOUBLE", "n DECIMAL(12,2)", "h HUGEINT", "v VARCHAR", "bl BLOB", "dt DATE", "ts TIMESTAMP",
                "tz TIMESTAMP WITH TIME ZONE", "u UUID");
        Map<String, Object> full = new LinkedHashMap<>();
        full.put("id", 1L);
        full.put("i", 70_000L);
        full.put("s", 7);
        full.put("b", true);
        full.put("f", 1.5f);
        full.put("d", 2.25d);
        full.put("n", new BigDecimal("12.5"));
        full.put("h", new BigInteger("123456789012345678901"));
        full.put("v", "text");
        full.put("bl", new byte[]{0, 1, (byte) 0xff});
        full.put("dt", LocalDate.parse("1000-01-01"));
        full.put("ts", LocalDateTime.parse("2024-06-01T12:34:56.123456"));
        full.put("tz", OffsetDateTime.parse("2024-06-01T12:34:56.123456+08:00"));
        full.put("u", UUID.fromString("123e4567-e89b-12d3-a456-426614174000"));
        Map<String, Object> empty = new LinkedHashMap<>();
        empty.put("id", 2L);

        writer.snapshotChunk(mapping, List.of(full, empty), 2);

        assertEquals(1, writer.appender().count(TargetAppender.Path.DIRECT));
        assertEquals(0, writer.appender().count(TargetAppender.Path.STAGED));
        assertEquals(List.of("1|70000|7|true|1.5|2.25|12.50|123456789012345678901|text|\\x00\\x01\\xFF|1000-01-01"
                        + "|2024-06-01 12:34:56.123456|1717216496123456|123e4567-e89b-12d3-a456-426614174000",
                        "2|||||||||||||"),
                rows("SELECT concat_ws('|', id, coalesce(CAST(i AS VARCHAR), ''), coalesce(CAST(s AS VARCHAR), ''),"
                        + " coalesce(CAST(b AS VARCHAR), ''), coalesce(CAST(f AS VARCHAR), ''),"
                        + " coalesce(CAST(d AS VARCHAR), ''), coalesce(CAST(n AS VARCHAR), ''),"
                        + " coalesce(CAST(h AS VARCHAR), ''), coalesce(v, ''), coalesce(CAST(bl AS VARCHAR), ''),"
                        + " coalesce(CAST(dt AS VARCHAR), ''), coalesce(CAST(ts AS VARCHAR), ''),"
                        + " coalesce(CAST(epoch_us(tz) AS VARCHAR), ''), coalesce(CAST(u AS VARCHAR), ''))"
                        + " FROM memory.sync.typed ORDER BY id"));
    }

    /**
     * PostgreSQL 快照读到的是文本：经临时表追加，由 DuckDB 的 CAST 转成列的类型。
     * Appender 建不起来的列类型（INTERVAL）也照样写入。
     */
    @Test
    void textIsStagedAndCastByDuckDb() throws Exception {
        TableMapping mapping = mapping("texts", "id BIGINT", "ts TIMESTAMP", "tz TIMESTAMP WITH TIME ZONE",
                "dt DATE", "n DECIMAL(10,2)", "iv INTERVAL", "flag BOOLEAN");
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", "5");
        row.put("ts", "2024-01-02 03:04:05.123456");
        row.put("tz", "2024-01-02 03:04:05+00");
        row.put("dt", "2024-01-02");
        row.put("n", "12.34");
        row.put("iv", "1 day 02:00:00");
        row.put("flag", true);

        writer.snapshotChunk(mapping, List.of(row), 1);

        assertEquals(0, writer.appender().count(TargetAppender.Path.DIRECT));
        assertEquals(1, writer.appender().count(TargetAppender.Path.STAGED));
        assertEquals(List.of("5|2024-01-02 03:04:05.123456|1704164645000000|2024-01-02|12.34|1 day 02:00:00|true"),
                rows("SELECT concat_ws('|', id, ts, epoch_us(tz), dt, n, iv, flag) FROM memory.sync.texts"));
        assertEquals(0L, scalar("SELECT count(*) FROM duckdb_tables() WHERE temporary"), "暂存表用完即删");
    }

    /**
     * 同一列里混着暂存表表示不了的 Java 类型（FLOAT 与 DOUBLE 转成文本时不同）：退回 VALUES 语句，值照样对。
     * 目标是 VARCHAR，所以也不能直接追加。
     */
    @Test
    void mixedValuesInOneColumnFallBackToStatements() throws Exception {
        TableMapping mapping = mapping("mixed", "id BIGINT", "v VARCHAR");
        writer.snapshotChunk(mapping, List.of(row(1L, 1.5f), row(2L, 2.25d)), 2);

        assertEquals(1, writer.appender().count(TargetAppender.Path.STATEMENT));
        assertEquals(List.of("1:1.5", "2:2.25"), rows("SELECT id || ':' || v FROM memory.sync.mixed ORDER BY id"));
    }

    /** 目标表比映射多了列（例如有人手工加了列）：不能直接追加，经临时表按列名插入，多出的列取默认值。 */
    @Test
    void extraTargetColumnsAreFilledByName() throws Exception {
        TableMapping mapping = mapping("extra", "id BIGINT", "v VARCHAR");
        try (Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE memory.sync.extra ADD COLUMN note VARCHAR DEFAULT 'n/a'");
        }
        writer.snapshotChunk(mapping, List.of(row(1L, "x")), 1);

        assertEquals(1, writer.appender().count(TargetAppender.Path.STAGED));
        assertEquals(List.of("1:x:n/a"), rows("SELECT id || ':' || v || ':' || note FROM memory.sync.extra"));
    }

    /** 不是 DuckLake 时整行替换写成 INSERT OR REPLACE：经临时表追加。 */
    @Test
    void replacingRowsIsStaged() throws Exception {
        TableMapping mapping = mapping("keyed", "id BIGINT", "v VARCHAR");
        apply(mapping, 1, ChangeEvent.insert("public", "keyed", row(1L, "a"), 1));
        apply(mapping, 2, ChangeEvent.update("public", "keyed", row(1L, "a"), row(1L, "b"), java.util.Set.of(), 2));

        assertEquals(1, writer.appender().count(TargetAppender.Path.DIRECT));
        assertEquals(1, writer.appender().count(TargetAppender.Path.STAGED));
        assertEquals(List.of("1:b"), rows("SELECT id || ':' || v FROM memory.sync.keyed"));
    }

    // ------------------------------------------------------------------

    /** 建目标表：{@code "名字 类型"}，第一列是主键。 */
    private TableMapping mapping(String table, String... columns) throws Exception {
        SourceTable source = new SourceTable("public", table, "postgres");
        TargetTable targetTable = new TargetTable("memory", "sync", table);
        for (String column : columns) {
            String name = column.substring(0, column.indexOf(' '));
            String type = column.substring(column.indexOf(' ') + 1);
            source.columns.add(new SourceTable.SourceColumn(name, type, java.sql.Types.OTHER, 0, 0));
            targetTable.add(new TargetTable.TargetColumn(name, type, name, null));
        }
        String key = columns[0].substring(0, columns[0].indexOf(' '));
        source.primaryKey.add(key);
        targetTable.primaryKey.add(key);
        TableMapping mapping = new TableMapping(source, targetTable, "job1");
        writer.prepare(List.of(mapping));
        return mapping;
    }

    private void apply(TableMapping mapping, long position, ChangeEvent... events) throws Exception {
        Map<String, TableMapping> byKey = new LinkedHashMap<>();
        byKey.put(mapping.sourceKey(), mapping);
        writer.apply("job1", new ChangeBatch(List.of(events), TxPosition.pg(position)), byKey, Integer.MAX_VALUE);
    }

    private static Map<String, Object> row(Object id, Object v) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("v", v);
        return row;
    }

    private long scalar(String sql) throws Exception {
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private List<String> rows(String sql) throws Exception {
        List<String> result = new ArrayList<>();
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                result.add(rs.getString(1));
            }
        }
        return result;
    }
}
