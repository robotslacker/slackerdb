package org.slackerdb.dbserver.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** psqlODBC 实测出来的问题；SQL 取自驱动实际发出的语句。 */
class OdbcProtocolTest {

    private static final String OP = "operator(pg_catalog.";
    private static DBInstance instance;

    @BeforeAll
    static void start() throws Exception {
        ServerConfiguration cfg = new ServerConfiguration();
        cfg.setPort(0);
        cfg.setData("odbcproto");
        cfg.setLog_level("WARN");
        instance = new DBInstance(cfg);
        instance.start();
        try (RawWire wire = new RawWire(instance)) {
            wire.query("create table my_parent(x varchar, b integer, a integer, primary key(a, b))");
            wire.query("create table myxparent(i integer)");
            wire.query("create table child(id integer primary key, pb integer, pa integer, "
                    + "foreign key(pa, pb) references my_parent(a, b))");
            wire.query("create index child_ix on child(pb, id)");
        }
    }

    @AfterAll
    static void stop() {
        instance.stop();
    }

    // ---------------------------------------------------------------- 目录函数

    private static List<List<String>> rows(String sql) throws Exception {
        try (RawWire wire = new RawWire(instance)) {
            RawWire.Reply reply = wire.query(sql);
            assertTrue(!reply.types().contains("E"), () -> new String(reply.raw('E').get(0), StandardCharsets.UTF_8));
            return reply.rows();
        }
    }

    @Test
    void sqlTablesPatternAndEscape() throws Exception {
        String sql = "select relname from pg_catalog.pg_class c, pg_catalog.pg_namespace n where relkind in ('r', 'v')"
                + " and nspname " + OP + "=) pg_catalog.current_schema() and relname " + OP + "~~) '%s'"
                + " and n.oid = relnamespace order by relname";
        assertEquals(List.of(List.of("my_parent"), List.of("myxparent")), rows(sql.formatted("my_parent")));
        assertEquals(List.of(List.of("my_parent")), rows(sql.formatted("my\\_parent")));
        // 字符串里的同样文字不改
        assertEquals(List.of(List.of("a operator(pg_catalog.=) b")), rows("select 'a operator(pg_catalog.=) b'"));
    }

    @Test
    void sqlPrimaryKeysInKeyOrder() throws Exception {
        assertEquals(List.of(List.of("a", "1", "my_parent_a_b_pkey"), List.of("b", "2", "my_parent_a_b_pkey")),
                rows("select ta.attname, ia.attnum, ic.relname from pg_catalog.pg_attribute ta,"
                        + " pg_catalog.pg_attribute ia, pg_catalog.pg_class tc, pg_catalog.pg_index i,"
                        + " pg_catalog.pg_namespace n, pg_catalog.pg_class ic where tc.relname " + OP + "=) 'my_parent'"
                        + " AND n.nspname " + OP + "=) pg_catalog.current_schema() AND tc.oid " + OP + "=) i.indrelid"
                        + " AND n.oid " + OP + "=) tc.relnamespace AND i.indisprimary " + OP + "=) 't'"
                        + " AND ia.attrelid " + OP + "=) i.indexrelid AND ta.attrelid " + OP + "=) i.indrelid"
                        + " AND ta.attnum " + OP + "=) i.indkey[ia.attnum-1] AND (NOT ta.attisdropped)"
                        + " AND (NOT ia.attisdropped) AND ic.oid " + OP + "=) i.indexrelid"
                        + " AND ia.attnum " + OP + "<=) i.indnkeyatts order by ia.attnum"));
    }

    @Test
    void sqlForeignKeysExpandsKeyColumns() throws Exception {
        assertEquals(List.of(List.of("a", "pa", "1"), List.of("b", "pb", "2")),
                rows("select a2.attname, a1.attname, i::int2 as \"KEY_SEQ\" from ((select conrelid, conkey, confrelid,"
                        + " confkey, pg_catalog.generate_series(pg_catalog.array_lower(conkey, 1),"
                        + " pg_catalog.array_upper(conkey, 1)) as i from pg_catalog.pg_constraint cn,"
                        + " pg_catalog.pg_class c where contype " + OP + "=) 'f' and conrelid = c.oid"
                        + " and relname " + OP + "=) 'child') ref"
                        + " inner join pg_catalog.pg_attribute a1 on a1.attrelid " + OP + "=) ref.conrelid"
                        + " and a1.attnum " + OP + "=) conkey[i])"
                        + " inner join pg_catalog.pg_attribute a2 on a2.attrelid " + OP + "=) ref.confrelid"
                        + " and a2.attnum " + OP + "=) confkey[i] order by ref.i"));
    }

    /** 驱动只认 int2vector（oid 22），其他类型报 07006。 */
    @Test
    void sqlStatisticsKeysAreInt2Vector() throws Exception {
        try (RawWire wire = new RawWire(instance)) {
            RawWire.Reply reply = wire.query("select c.relname, i.indkey, i.indisunique, i.indisclustered, a.amname,"
                    + " c.relhasrules, n.nspname, c.oid, 0, i.indoption from pg_catalog.pg_index i, pg_catalog.pg_class c,"
                    + " pg_catalog.pg_class d, pg_catalog.pg_am a, pg_catalog.pg_namespace n where d.relname " + OP
                    + "=) 'child' and n.nspname " + OP + "=) 'main' and n.oid " + OP + "=) d.relnamespace and d.oid " + OP
                    + "=) i.indrelid and i.indexrelid " + OP + "=) c.oid and c.relam " + OP + "=) a.oid"
                    + " order by i.indisprimary desc, i.indisunique, n.nspname, c.relname");
            assertTrue(reply.columns().get(1).endsWith(":22"), reply.columns().toString());
            assertTrue(reply.columns().get(9).endsWith(":22"), reply.columns().toString());
            assertEquals(List.of("child_id_pkey", "1"), reply.rows().get(0).subList(0, 2));
            assertEquals(List.of("child_ix", "2 1"), reply.rows().get(1).subList(0, 2));
            // 驱动按 32 位接收索引 oid
            for (List<String> row : reply.rows()) {
                Integer.parseInt(row.get(7));
            }
        }
    }

    // ---------------------------------------------------------------- 参数类型

    /** 参数不声明类型、按二进制发送。修复前当成文本：高位字节报错，\\x41 被悄悄改写成 A。 */
    @Test
    void undeclaredBinaryParameterUsesInferredType() throws Exception {
        byte[] all = new byte[256];
        for (int i = 0; i < all.length; i++) {
            all[i] = (byte) i;
        }
        try (RawWire wire = new RawWire(instance)) {
            wire.query("create temp table bin(b blob, i integer, v varchar)");
            for (byte[] value : new byte[][]{all, "\\x41".getBytes(StandardCharsets.UTF_8), {'\\'}}) {
                wire.extended("insert into bin values ($1, $2, $3)", new int[0], 1, value,
                        ByteBuffer.allocate(4).putInt(7).array(), "中".getBytes(StandardCharsets.UTF_8));
                List<String> row = wire.query("select hex(b), i, v from bin").rows().get(0);
                assertArrayEquals(value, java.util.HexFormat.of().parseHex(row.get(0)));
                assertEquals(List.of("7", "中"), row.subList(1, 3));
                wire.query("delete from bin");
            }
        }
    }

    /** SQLDescribeParam：没声明的参数回推断出的类型，声明过的保持原样。 */
    @Test
    void parameterDescriptionFillsInferredTypes() throws Exception {
        try (RawWire wire = new RawWire(instance)) {
            wire.query("create temp table d(a integer, b varchar, c timestamp, e bigint)");
            wire.send('P', wire.parseBody("insert into d values ($1, $2, $3, $4)", new int[]{0, 0, 0, 23}));
            wire.send('D', new byte[]{'S', 0});
            wire.send('S', new byte[0]);
            ByteBuffer body = ByteBuffer.wrap(wire.readUntilReady().raw('t').get(0));
            assertEquals(4, body.getShort());
            assertEquals(List.of(23, 1043, 1114, 23),
                    List.of(body.getInt(), body.getInt(), body.getInt(), body.getInt()));
        }
    }

    // ---------------------------------------------------------------- UseDeclareFetch=1

    @Test
    void declareAndFetchInOneMessage() throws Exception {
        try (RawWire wire = new RawWire(instance)) {
            RawWire.Reply reply = wire.query("BEGIN;declare \"SQL_CUR1\" cursor with hold for select * from range(5) ;"
                    + "fetch 2 in \"SQL_CUR1\"");
            assertEquals("CCTDDCZ", reply.types());
            assertEquals(List.of(List.of("2"), List.of("3"), List.of("4")), wire.query("fetch 100 in \"SQL_CUR1\"").rows());
            wire.query("close \"SQL_CUR1\"");
            // 出错后丢弃其余语句，客户端看到的是真正的原因而不是 25P02
            reply = wire.query("declare c2 cursor for select nosuch;fetch 2 in c2");
            assertEquals("EZ", reply.types());
            assertTrue(new String(reply.raw('E').get(0), StandardCharsets.UTF_8).contains("C42703"));
        }
    }

    // ---------------------------------------------------------------- 临时表

    @Test
    void temporaryTablesEndWithTheSession() throws Exception {
        for (String create : new String[]{"create temp table leak(a integer)",
                "CREATE OR REPLACE TEMPORARY TABLE leak(a integer)",
                "do $$ begin execute immediate 'create temp table leak(a integer)'; end $$"}) {
            try (RawWire wire = new RawWire(instance)) {
                wire.query(create);
                assertEquals("CZ", wire.query("insert into leak values (42)").types(), create);
            }
            Thread.sleep(300);
            RawWire[] sessions = new RawWire[6];
            for (int i = 0; i < sessions.length; i++) {
                sessions[i] = new RawWire(instance);
                assertEquals(List.of(List.of("0")), sessions[i].query(
                        "select count(*) from duckdb_tables() where table_name = 'leak'").rows(), create);
            }
            for (RawWire session : sessions) {
                session.close();
            }
        }
    }
}
