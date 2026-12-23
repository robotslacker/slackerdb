package org.slackerdb.dbserver.sql;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CopySyntaxTest {

    @Test
    void legacyOptions() {
        // psycopg2 的 copy_to / copy_from
        assertEquals("COPY \"t\" TO stdout (DELIMITER '\t', NULL '\\N')",
                CopySyntax.normalize("COPY \"t\" TO stdout WITH DELIMITER AS E'\\t' NULL AS E'\\\\N'"));
        assertEquals("copy t(a) from stdin (FORMAT 'CSV', HEADER 'TRUE', QUOTE '''', NULL '')",
                CopySyntax.normalize("copy t(a) from stdin csv header quote '''' null as '' ;\0"));
        assertEquals("copy t to stdout (FORMAT 'BINARY')", CopySyntax.normalize("copy t to stdout with binary"));
        assertEquals("copy t to stdout (DELIMITER '|')", CopySyntax.normalize("copy t to stdout using delimiters '|'"));
    }

    @Test
    void parenthesizedOptions() {
        assertEquals("copy (select 'to stdin') to stdout (FORMAT 'csv', HEADER 'TRUE', DELIMITER '\t')",
                CopySyntax.normalize("copy (select 'to stdin') to stdout with (format csv, header, delimiter = E'\\t')"));
        assertEquals("copy t to stdout", CopySyntax.normalize("copy t to stdout;"));
    }

    @Test
    void badOptionsAreReportedNotIgnored() {
        for (String tail : new String[]{"garbage", "csv force quote a", "delimiter", "delimiter as x", "csv csv",
                "(format csv) csv", "(force_quote (a))", "(format csv", "; select 1"}) {
            assertThrows(IllegalArgumentException.class, () -> CopySyntax.normalize("copy t to stdout " + tail), tail);
        }
    }

    @Test
    void recognizesClientStreams() {
        assertTrue(CopySyntax.isClientStream("/* x */ -- y\n COPY t FROM STDIN garbage"));
        assertTrue(CopySyntax.isImport("copy t from stdin"));
        assertFalse(CopySyntax.isImport("copy (select 1 from x) to stdout"));
        for (String sql : new String[]{"copy t to 'stdout'", "copy t to '/tmp/f' (format parquet, partition_by (a))",
                "copy (select 1) to 'x.csv'", "select 'copy t to stdout'", "", "copy", "copy t to"}) {
            assertFalse(CopySyntax.isClientStream(sql), sql);
            assertEquals(sql, CopySyntax.normalize(sql));
            assertDoesNotThrow(() -> CopySyntax.rejectServerStdio(sql));
        }
        assertThrows(SQLException.class, () -> CopySyntax.rejectServerStdio("copy t to stdout"));
    }
}
