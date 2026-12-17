package org.slackerdb.dbsyncer.source.postgres;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class PgValuesTest {

    @Test
    void moneyDoesNotDependOnTheLocaleFormat() {
        assertEquals(new BigDecimal("1234.56"), PgValues.parseMoney("$1,234.56", 2));
        assertEquals(new BigDecimal("1234.56"), PgValues.parseMoney("1.234,56 €", 2));
        assertEquals(new BigDecimal("-1.00"), PgValues.parseMoney("-$1.00", 2));
        assertEquals(new BigDecimal("-1.00"), PgValues.parseMoney("($1.00)", 2));
        assertEquals(new BigDecimal("1235"), PgValues.parseMoney("¥1,235", 0));
        assertEquals(new BigDecimal("-92233720368547758.08"), PgValues.parseMoney("-$92,233,720,368,547,758.08", 2));
    }

    @Test
    void bcDatesAndTimestampsUseTheDuckDbForm() {
        assertEquals("0044-03-15 (BC)", PgValues.normalizeEra("0044-03-15 BC"));
        assertEquals("1500-01-01 (BC) 00:00:00", PgValues.normalizeEra("1500-01-01 00:00:00 BC"));
        assertEquals("1500-01-01 (BC) 00:00:00.5+00", PgValues.normalizeEra("1500-01-01 00:00:00.5+00 BC"));
        assertEquals("2024-06-01 12:00:00", PgValues.normalizeEra("2024-06-01 12:00:00"));
        assertEquals("infinity", PgValues.convert(PgValues.DATE, "infinity", 2));
    }

    @Test
    void byteaInHexAndEscapeFormats() {
        assertArrayEquals(new byte[]{(byte) 0xDE, (byte) 0xAD, 0x00}, PgValues.decodeBytea("\\xdead00"));
        assertArrayEquals(new byte[0], PgValues.decodeBytea("\\x"));
        assertArrayEquals(new byte[]{'a', '\\', 0x00, (byte) 0xFF}, PgValues.decodeBytea("a\\\\\\000\\377"));
    }

    @Test
    void valuesThatCannotBeParsedStayText() {
        // numeric NaN 放不进 DECIMAL：保留文本，由写入报错而不是变成 NULL
        assertEquals("NaN", PgValues.convert(PgValues.NUMERIC, "NaN", 2));
        assertEquals(Double.NEGATIVE_INFINITY, PgValues.convert(PgValues.FLOAT8, "-Infinity", 2));
        assertEquals("24:00:00", PgValues.convert(1083, "24:00:00", 2));
    }
}
