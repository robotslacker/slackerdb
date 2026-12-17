package org.slackerdb.dbsyncer.source.mysql;

import org.junit.jupiter.api.Test;
import org.slackerdb.dbsyncer.model.SourceTable;

import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.BitSet;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * MySQL 值解码的单测；端到端对照见 {@code MySqlTypeMatrixIntegrationTest}。
 *
 * <p>binlog 字节由测试里按 MySQL 源码（{@code my_time_packed_to_binary}、
 * {@code TIME_to_longlong_datetime_packed}）编码得到，再交给被测的解码器。</p>
 */
class MySqlValueDecoderTest {

    // ------------------------------------------------------------------ TIME2

    @Test
    void decodesTime2IncludingNegativeAndOver24Hours() {
        assertTime("12:34:56", 0);
        assertTime("00:00:00", 0);
        assertTime("-838:59:59", 0);
        assertTime("838:59:59", 0);
        assertTime("-00:00:01", 0);
        for (int fsp = 1; fsp <= 6; fsp++) {
            String fraction = "500000".substring(0, fsp);
            assertTime("12:34:56." + fraction, fsp);
            assertTime("-00:00:01." + fraction, fsp);
            assertTime("-838:59:58." + "9".repeat(fsp), fsp);
            assertTime("100:00:00." + "0".repeat(fsp - 1) + "1", fsp);
        }
    }

    private static void assertTime(String text, int fsp) {
        byte[] bytes = encodeTime2(text, fsp);
        assertEquals(text, MySqlValueDecoder.formatTime(MySqlRowsDeserializers.time2Packed(fsp, bytes), fsp),
                "TIME(" + fsp + ") " + text);
    }

    /** MySQL {@code TIME_to_longlong_time_packed} + {@code my_time_packed_to_binary}。 */
    private static byte[] encodeTime2(String text, int fsp) {
        boolean negative = text.startsWith("-");
        String[] parts = (negative ? text.substring(1) : text).split("[:.]");
        long hour = Long.parseLong(parts[0]);
        long minute = Long.parseLong(parts[1]);
        long second = Long.parseLong(parts[2]);
        long micros = parts.length > 3 ? Long.parseLong((parts[3] + "000000").substring(0, 6)) : 0;
        long hms = (hour << 12) | (minute << 6) | second;
        long packed = (hms << 24) + micros;
        if (negative) {
            packed = -packed;
        }
        long intPart = packed >> 24;           // C 的算术右移
        long fracPart = packed % (1L << 24);   // C 的取余（符号随被除数）
        byte[] out = new byte[3 + (fsp + 1) / 2];
        switch (fsp) {
            case 1, 2 -> {
                store(out, 0, 3, 0x800000L + intPart);
                out[3] = (byte) (fracPart / 10_000);
            }
            case 3, 4 -> {
                store(out, 0, 3, 0x800000L + intPart);
                store(out, 3, 2, fracPart / 100);
            }
            case 5, 6 -> store(out, 0, 6, packed + 0x800000000000L);
            default -> store(out, 0, 3, 0x800000L + intPart);
        }
        return out;
    }

    // ------------------------------------------------------------------ DATE / DATETIME2

    @Test
    void decodesDatesWithTheProlepticGregorianCalendar() {
        assertEquals(LocalDate.of(1000, 1, 1), MySqlRowsDeserializers.date((1000 << 9) | (1 << 5) | 1));
        assertEquals(LocalDate.of(9999, 12, 31), MySqlRowsDeserializers.date((9999 << 9) | (12 << 5) | 31));
        assertEquals(LocalDate.of(1582, 10, 10), MySqlRowsDeserializers.date((1582 << 9) | (10 << 5) | 10));
        assertNull(MySqlRowsDeserializers.date(0), "zero date");
        assertNull(MySqlRowsDeserializers.date((2024 << 9) | 10), "month 0");
        assertNull(MySqlRowsDeserializers.date((2024 << 9) | (2 << 5) | 31), "2024-02-31");
    }

    @Test
    void decodesDateTime2WithMicroseconds() {
        assertDateTime(LocalDateTime.of(1000, 1, 1, 0, 0, 0), 0);
        assertDateTime(LocalDateTime.of(9999, 12, 31, 23, 59, 59), 0);
        assertDateTime(LocalDateTime.of(2024, 6, 1, 12, 34, 56, 123_456_000), 6);
        assertDateTime(LocalDateTime.of(2024, 6, 1, 12, 34, 56, 789_000_000), 3);
        assertDateTime(LocalDateTime.of(2024, 6, 1, 12, 34, 56, 100_000_000), 1);
        assertNull(MySqlRowsDeserializers.dateTime2(0, encodeDateTime2(0, 0, 0, 0, 0, 0, 0, 0)), "zero datetime");
        assertNull(MySqlRowsDeserializers.dateTime2(0, encodeDateTime2(2024, 6, 0, 12, 0, 0, 0, 0)), "day 0");
    }

    private static void assertDateTime(LocalDateTime value, int fsp) {
        byte[] bytes = encodeDateTime2(value.getYear(), value.getMonthValue(), value.getDayOfMonth(),
                value.getHour(), value.getMinute(), value.getSecond(), value.getNano() / 1000, fsp);
        assertEquals(value, MySqlRowsDeserializers.dateTime2(fsp, bytes), "DATETIME(" + fsp + ") " + value);
    }

    private static byte[] encodeDateTime2(int year, int month, int day, int hour, int minute, int second,
                                          long micros, int fsp) {
        long ymd = (((long) year * 13 + month) << 5) | day;
        long hms = ((long) hour << 12) | ((long) minute << 6) | second;
        byte[] out = new byte[5 + (fsp + 1) / 2];
        store(out, 0, 5, ((ymd << 17) | hms) + 0x8000000000L);
        switch (fsp) {
            case 1, 2 -> out[5] = (byte) (micros / 10_000);
            case 3, 4 -> store(out, 5, 2, micros / 100);
            case 5, 6 -> store(out, 5, 3, micros);
            default -> {
            }
        }
        return out;
    }

    private static void store(byte[] out, int offset, int length, long value) {
        for (int i = length - 1; i >= 0; i--) {
            out[offset + i] = (byte) value;
            value >>= 8;
        }
    }

    // ------------------------------------------------------------------ snapshot

    @Test
    void snapshotExpressionsLetMySqlRenderTemporalValues() {
        assertEquals("CAST(`c` AS CHAR) AS `c`",
                MySqlValueDecoder.snapshotExpression(column("timestamp(3)", 0), "`c`"));
        assertEquals("CAST(`c` AS CHAR) AS `c`", MySqlValueDecoder.snapshotExpression(column("time", 0), "`c`"));
        assertEquals("(`c` + 0) AS `c`", MySqlValueDecoder.snapshotExpression(column("tinyint(1)", 1), "`c`"));
        assertEquals("(`c` + 0) AS `c`", MySqlValueDecoder.snapshotExpression(column("year", 0), "`c`"));
        assertEquals("`c`", MySqlValueDecoder.snapshotExpression(column("varchar(10)", 10), "`c`"));
    }

    @Test
    void snapshotValuesBecomeCanonicalValues() {
        assertEquals(OffsetDateTime.parse("2024-06-01T04:34:56.789Z"),
                MySqlValueDecoder.fromSnapshot(column("timestamp(3)", 0), "2024-06-01 04:34:56.789"));
        assertNull(MySqlValueDecoder.fromSnapshot(column("timestamp", 0), "0000-00-00 00:00:00"));
        assertEquals(LocalDateTime.of(2024, 6, 1, 12, 34, 56, 1000),
                MySqlValueDecoder.fromSnapshot(column("datetime(6)", 0), "2024-06-01 12:34:56.000001"));
        assertEquals(LocalDate.of(1000, 1, 1), MySqlValueDecoder.fromSnapshot(column("date", 0), "1000-01-01"));
        assertNull(MySqlValueDecoder.fromSnapshot(column("date", 0), "2024-02-31"));
        assertEquals("-838:59:59", MySqlValueDecoder.fromSnapshot(column("time", 0), "-838:59:59"));
        assertEquals("{\"a\":1,\"s\":\"x y\"}",
                MySqlValueDecoder.fromSnapshot(column("json", 0), "{\"a\": 1, \"s\": \"x y\"}"));
    }

    @Test
    void bitsHaveTheSameFormOnBothPaths() {
        SourceTable.SourceColumn bit10 = column("bit(10)", 10);
        BitSet set = new BitSet();
        set.set(0);
        set.set(2);
        set.set(9);
        assertEquals("1000000101", MySqlValueDecoder.decode(bit10, set));
        assertEquals("1000000101", MySqlValueDecoder.fromSnapshot(bit10, new byte[]{0x02, 0x05}));
        SourceTable.SourceColumn bit1 = column("bit(1)", 1);
        assertEquals(true, MySqlValueDecoder.decode(bit1, set));
        assertEquals(true, MySqlValueDecoder.fromSnapshot(bit1, true));
    }

    @Test
    void minifiesJsonOutsideStringsOnly() {
        assertEquals("{\"k\":\"a b\\n\\\"q\\\" }\",\"l\":[1,2]}",
                MySqlValueDecoder.minifyJson("{ \"k\" : \"a b\\n\\\"q\\\" }\" , \"l\": [1, 2] }"));
    }

    @Test
    void mapsMySqlCharsetNames() {
        SourceTable.SourceColumn latin1 = column("varchar(10)", 10);
        latin1.characterSet = "latin1";
        assertEquals("windows-1252", MySqlValueDecoder.charset(latin1).name());
        latin1.characterSet = "utf8mb4";
        assertEquals("UTF-8", MySqlValueDecoder.charset(latin1).name());
    }

    /** 反射取库内部的 TABLE_MAP 映射：升级 mysql-binlog-connector-java 时这里会先失败。 */
    @Test
    void binlogDeserializerCanBeAssembled() {
        assertDoesNotThrow(MySqlRowsDeserializers::create);
    }

    private static SourceTable.SourceColumn column(String definition, int size) {
        String base = definition.split("[ (]", 2)[0];
        SourceTable.SourceColumn column = new SourceTable.SourceColumn("c", base, Types.OTHER, size, 0);
        column.typeDefinition = definition;
        return column;
    }
}
