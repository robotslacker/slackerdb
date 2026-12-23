package org.slackerdb.dbserver.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * psycopg2 / psycopg3 实测出来的协议问题。pgjdbc 会绕开其中大多数（它自己合并 COPY 报文、
 * 不描述游标门户），因此直接按报文断言。
 */
class PsycopgProtocolTest {

    private static DBInstance instance;

    @BeforeAll
    static void start() throws Exception {
        ServerConfiguration cfg = new ServerConfiguration();
        cfg.setPort(0);
        cfg.setData("psyproto");
        cfg.setLog_level("WARN");
        instance = new DBInstance(cfg);
        instance.start();
        try (RawWire wire = new RawWire(instance)) {
            wire.query("create table t(a integer, b varchar)");
            wire.query("insert into t select i, 'r' || i from range(3) x(i)");
        }
    }

    @AfterAll
    static void stop() {
        instance.stop();
    }

    // ---------------------------------------------------------------- COPY

    /** copy_to / copy_from 用旧式选项。修复前语句漏给 DuckDB，读写的是服务器自己的标准输入输出。 */
    @Test
    void legacyCopyOptions() throws Exception {
        try (RawWire wire = new RawWire(instance)) {
            assertEquals(List.of("0|r0\n", "1|r1\n", "2|r2\n"),
                    wire.query("COPY \"t\" TO stdout WITH DELIMITER AS '|' NULL AS E'\\\\N'").copyData());
            assertEquals(List.of("a,b\n", "0,r0\n", "1,r1\n", "2,r2\n"),
                    wire.query("copy t to stdout csv header").copyData());

            wire.query("create temp table legacy(a integer, b varchar)");
            assertEquals("G", wire.query("COPY \"legacy\" (\"a\",\"b\") FROM stdin WITH DELIMITER AS '|' NULL AS ''")
                    .types());
            wire.send('d', "7|x\n8|\n".getBytes(StandardCharsets.UTF_8));
            wire.send('c', new byte[0]);
            wire.readUntilReady();
            assertEquals(List.of("7,x\n", "8,\n"), wire.query("copy legacy to stdout csv").copyData());
        }
    }

    @Test
    void copyNeverReachesTheServersOwnStdio() throws Exception {
        try (RawWire wire = new RawWire(instance)) {
            for (String sql : new String[]{"copy t to stdout garbage", "copy t to stdout (force_quote (a))",
                    "copy t from stdin garbage", "select 1; copy t to stdout"}) {
                String types = wire.query(sql).types();
                assertTrue(types.contains("E") && !types.contains("H") && !types.contains("G"), sql + " → " + types);
            }
            assertEquals("ZE", wire.extended("copy t to stdout garbage", new int[0]).types()
                    .replaceAll(".*(E).*(Z)", "$2$1"));
        }
    }

    /** copy.rows() 按"一个报文一行"解析：文本、CSV、二进制都必须如此（含走 ResultSet 路径的 BLOB）。 */
    @Test
    void oneRowPerCopyDataMessage() throws Exception {
        try (RawWire wire = new RawWire(instance)) {
            assertEquals(5000, wire.query("copy (select i, 'x' || i from range(5000) r(i)) to stdout").copyData().size());
            assertEquals(5000, wire.query("copy (select 'a'::blob, i from range(5000) r(i)) to stdout csv")
                    .copyData().size());
            // 文件头与第一行同帧，结束标志单独一帧
            List<byte[]> binary = wire.query("copy (select i::integer from range(3) r(i)) to stdout (format binary)").raw('d');
            assertEquals(List.of(19 + 10, 10, 10, 2), binary.stream().map(b -> b.length).collect(Collectors.toList()));
            assertEquals(1, wire.query("copy (select 1 where false) to stdout (format binary)").raw('d').size());
        }
    }

    /** write_row() 按 CopyInResponse 声明的格式编码。 */
    @Test
    void copyInResponseDeclaresBinary() throws Exception {
        try (RawWire wire = new RawWire(instance)) {
            wire.query("create temp table bin(a integer, b varchar)");
            assertArrayEquals(new byte[]{1, 0, 2, 0, 1, 0, 1},
                    wire.query("copy bin from stdin (format binary)").raw('G').get(0));
            wire.send('f', new byte[]{0});
            wire.readUntilReady();
            assertArrayEquals(new byte[]{0, 0, 2, 0, 0, 0, 0}, wire.query("copy bin from stdin").raw('G').get(0));
            wire.send('f', new byte[]{0});
            wire.readUntilReady();
        }
    }

    // ---------------------------------------------------------------- 游标门户

    @Test
    void describeCursorAsPortal() throws Exception {
        try (RawWire wire = new RawWire(instance)) {
            wire.query("begin");
            wire.extended("DECLARE \"big Cursor\" CURSOR FOR select a, b from t", new int[0]);
            wire.send('D', "Pbig Cursor\0".getBytes(StandardCharsets.UTF_8));
            wire.send('S', new byte[0]);
            assertEquals(List.of("a:23", "b:1043"), wire.readUntilReady().columns());
            wire.send('D', "Pnosuch\0".getBytes(StandardCharsets.UTF_8));
            wire.send('S', new byte[0]);
            assertEquals("EZ", wire.readUntilReady().types());
        }
    }

    // ---------------------------------------------------------------- 参数类型

    /** 描述的列数、类型必须与 DataRow 一致；21 = smallint，0 = 未声明（psycopg3 对字符串就是这样发的）。 */
    @Test
    void resultColumnsWithUntypedParameters() throws Exception {
        try (RawWire wire = new RawWire(instance)) {
            RawWire.Reply reply = wire.extended("select $1, $2", new int[]{21, 0}, "1", "a");
            assertEquals(List.of("21", "1043"), oids(reply));
            assertEquals(List.of("1", "a"), reply.row());

            reply = wire.extended("select $1 is null, '$1', 2", new int[]{0}, "x");
            assertEquals(List.of("16", "1043", "23"), oids(reply));

            // DuckDB 自己能推断时保持原样：未声明的参数不能把整列变成文本
            reply = wire.extended("select coalesce($1, 3)", new int[]{0}, "5");
            assertEquals(List.of("23"), oids(reply));
            // 已有显式转换的参数不重复转换
            reply = wire.extended("select $1::integer, $2", new int[]{0, 0}, "5", "b");
            assertEquals(List.of("23", "1043"), oids(reply));
        }
    }

    @Test
    void anyWithListParameter() throws Exception {
        try (RawWire wire = new RawWire(instance)) {
            // 1005 = smallint[]
            assertEquals(List.of("2"), wire.extended("select count(*) from t where a = any($1)",
                    new int[]{1005}, "{1,2}").row());
            assertEquals(List.of("1"), wire.extended("select count(*) from t where a <> ALL ( $1 )",
                    new int[]{0}, "{1,2}").row());
            assertEquals(List.of("1"), wire.extended("select count(*) from t where b = any($1)",
                    new int[]{0}, "{r1,zz}").row());
            // 显式事务里也一样：重试 prepare 不能把事务弄坏。空列表是 psycopg3 的常见情况
            wire.query("begin");
            assertEquals(List.of("0"), wire.extended("select count(*) from t where a = any($1)",
                    new int[]{0}, "{}").row());
            assertEquals(List.of("1"), wire.extended(
                    "select count(*) from t where b = any($1) and a = any($2) and a <> all($3)",
                    new int[]{0, 0, 0}, "{r0,r1}", "{0,1}", "{0}").row());
            wire.extended("DECLARE c CURSOR FOR select a from t where a = any($1)", new int[]{1005}, "{1}");
            assertEquals(List.of("1"), wire.query("fetch all from c").row());
        }
    }

    private static List<String> oids(RawWire.Reply reply) {
        return reply.columns().stream().map(c -> c.substring(c.lastIndexOf(':') + 1)).collect(Collectors.toList());
    }
}
