package org.slackerdb.dbserver.sql;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class PgLiteralsTest {

    @Test
    void arrayLiterals() {
        assertEquals("SELECT id = ANY (['1','2']::integer[])",
                PgLiterals.rewrite("SELECT id = ANY ('{1,2}'::integer[])"));
        assertEquals("x(['a','b,c',NULL,'NULL','q\"x','it''s']::character varying[])",
                PgLiterals.rewrite("x('{a,\"b,c\",NULL,\"NULL\",\"q\\\"x\",it''s}'::character varying[])"));
        assertEquals("['b\\s']::text[]", PgLiterals.rewrite("E'{\"b\\\\\\\\s\"}'::text[]"));
        assertEquals("[]::numeric(18,4)[]", PgLiterals.rewrite("'{}'::numeric(18,4)[]"));
        // PG 的 int[] 可以装二维数组，DuckDB 要按维数声明
        assertEquals("[['1','2'],['3','4']]::int[][]", PgLiterals.rewrite("'{{1,2},{3,4}}'::pg_catalog.int[]"));
        assertEquals("[from_hex('00ff')]::bytea[]", PgLiterals.rewrite("'{\"\\\\x00ff\"}'::bytea[]"));
    }

    @Test
    void byteaLiterals() {
        assertEquals("from_hex('00fF')", PgLiterals.rewrite("'\\x00fF'::bytea"));
        assertEquals("b = from_hex('dead') AND 1=1", PgLiterals.rewrite("b = E'\\\\xdead'::bytea AND 1=1"));
        assertEquals("from_hex('')", PgLiterals.rewrite("'\\x'::pg_catalog.bytea"));
    }

    @Test
    void everythingElseIsUntouched() {
        for (String sql : new String[]{
                "select '{\"a\":1}'::json", "select '[1,2]'::int[]", "select '{1,2'::int[]", "select '{1,2}'",
                "select '{1,2}'::text", "select 'x ''{1}''::int[] y'", "select \"'{1}'::int[]\" from t",
                "select $$'{1}'::int[]$$", "select '\\xABC'::bytea", "select '\\x00\\xFF'::bytea",
                "select 'abc'::bytea", "select {'a': 1}::struct(a int)", "select 'open {1}::int[]"}) {
            assertSame(sql, PgLiterals.rewrite(sql), sql);
        }
    }

    @Test
    void parameters() {
        assertEquals("[\"1\", NULL, \"a\\\"b\"]", PgLiterals.arrayParameterToDuckDb("{1,null,\"a\\\"b\"}", false));
        assertEquals("[[\"1\"], [\"2\"]]", PgLiterals.arrayParameterToDuckDb("{{1},{2}}", false));
        assertNull(PgLiterals.arrayParameterToDuckDb("[1, 2]", false));
        assertArrayEquals(new byte[]{0, -1, 65}, PgLiterals.byteaParameter("\\x00ff41"));
        assertArrayEquals(new byte[]{'a', 0, '\\', 'b'}, PgLiterals.byteaParameter("a\\000\\\\b"));
        assertNull(PgLiterals.byteaParameter("\\x00\\xFF"));
        assertEquals("integer[]", PgLiterals.castTypeOfParameter("a = ANY ($1::integer[]) and b = $11::bytea", 1));
        assertEquals("BYTEA", PgLiterals.castTypeOfParameter("a = ANY ($1::integer[]) and b = $11::bytea", 11));
        assertNull(PgLiterals.castTypeOfParameter("a = $1::integer", 1));
    }
}
