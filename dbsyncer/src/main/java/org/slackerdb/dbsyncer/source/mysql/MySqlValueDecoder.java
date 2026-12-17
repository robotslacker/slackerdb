package org.slackerdb.dbsyncer.source.mysql;

import com.github.shyiko.mysql.binlog.event.deserialization.json.JsonBinary;
import org.slackerdb.dbsyncer.model.SourceTable;
import org.slackerdb.dbsyncer.model.TypeMapper;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MySQL 值 → DuckDB 可绑定值。快照（JDBC）和增量（binlog）两条路径必须产出<b>同一种</b> Java 值：
 *
 * <table>
 *   <caption>规范值</caption>
 *   <tr><th>MySQL</th><th>Java 值</th><th>说明</th></tr>
 *   <tr><td>DATE</td><td>{@link LocalDate}</td><td>无时区</td></tr>
 *   <tr><td>DATETIME</td><td>{@link LocalDateTime}</td><td>无时区，保留微秒</td></tr>
 *   <tr><td>TIMESTAMP</td><td>{@link OffsetDateTime}（UTC）</td><td>绝对时刻</td></tr>
 *   <tr><td>TIME</td><td>MySQL 文本 {@code [-]HH:MM:SS[.f]}</td><td>可为负、可超过 24h</td></tr>
 *   <tr><td>YEAR / TINYINT</td><td>整数</td><td></td></tr>
 *   <tr><td>BIT(1)</td><td>{@link Boolean}</td><td></td></tr>
 *   <tr><td>BIT(n)</td><td>n 位 {@code 0/1} 文本</td><td>高位在前、补足 n 位</td></tr>
 *   <tr><td>JSON</td><td>紧凑 JSON 文本</td><td>去掉结构空白</td></tr>
 *   <tr><td>零日期/非法日期</td><td>{@code null}</td><td></td></tr>
 * </table>
 *
 * <p>快照端不用 {@code ResultSet.getObject} 的默认转换（会按 JVM/会话时区换算日期时间、
 * 把 TIME 当成钟点、把 YEAR 当日期、把 {@code TINYINT(1)} 当布尔），而是用
 * {@link #snapshotExpression} 让 MySQL 自己给出文本或整数，再由 {@link #fromSnapshot} 解析。
 * 快照会话的 {@code time_zone} 固定为 {@code +00:00}，TIMESTAMP 文本因此是 UTC。</p>
 *
 * <p>增量端：DATE / DATETIME / TIME 由 {@link MySqlRowsDeserializers} 直接解码成规范值
 * （库自带的实现会丢 TIME 的负号、对 1582 年以前的日期按儒略历计算）；TIMESTAMP 在
 * {@code DATE_AND_TIME_AS_LONG_MICRO} 模式下是真实的 epoch 微秒。</p>
 */
public final class MySqlValueDecoder {

    private static final Pattern MEMBER = Pattern.compile("'((?:[^']|'')*)'");

    /** binlog 里非法日期（零日期等）的占位值，见 {@code INVALID_DATE_AND_TIME_AS_MIN_VALUE}。 */
    static final long INVALID_TEMPORAL = Long.MIN_VALUE;

    private static final long MICROS_PER_SECOND = 1_000_000L;
    private static final long MICROS_PER_DAY = 86_400L * MICROS_PER_SECOND;

    private static final DateTimeFormatter DATE_TIME = new DateTimeFormatterBuilder()
            .appendPattern("uuuu-MM-dd HH:mm:ss")
            .optionalStart()
            .appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true)
            .optionalEnd()
            .toFormatter(Locale.ROOT);

    /** MySQL 字符集名 → Java 字符集名；MySQL 的 latin1 实际是 cp1252。 */
    private static final Map<String, String> CHARSETS = Map.ofEntries(
            Map.entry("utf8mb4", "UTF-8"),
            Map.entry("utf8mb3", "UTF-8"),
            Map.entry("utf8", "UTF-8"),
            Map.entry("latin1", "windows-1252"),
            Map.entry("ascii", "US-ASCII"),
            Map.entry("gbk", "GBK"),
            Map.entry("gb2312", "GB2312"),
            Map.entry("gb18030", "GB18030"),
            Map.entry("big5", "Big5"),
            Map.entry("ujis", "EUC-JP"),
            Map.entry("sjis", "Shift_JIS"),
            Map.entry("cp932", "windows-31j"),
            Map.entry("euckr", "EUC-KR"),
            Map.entry("ucs2", "UTF-16"),
            Map.entry("utf16", "UTF-16"),
            Map.entry("utf16le", "UTF-16LE"),
            Map.entry("utf32", "UTF-32"),
            Map.entry("cp1250", "windows-1250"),
            Map.entry("cp1251", "windows-1251"),
            Map.entry("cp1256", "windows-1256"),
            Map.entry("cp1257", "windows-1257"),
            Map.entry("latin2", "ISO-8859-2"),
            Map.entry("greek", "ISO-8859-7"),
            Map.entry("hebrew", "ISO-8859-8"),
            Map.entry("latin5", "ISO-8859-9"),
            Map.entry("koi8r", "KOI8-R"),
            Map.entry("koi8u", "KOI8-U"),
            Map.entry("tis620", "TIS-620"));

    private MySqlValueDecoder() {
    }

    // ------------------------------------------------------------------ snapshot

    /**
     * 快照 {@code SELECT} 里这一列的表达式（已带别名）。
     *
     * @param quoted 已经用反引号引用好的列名
     */
    public static String snapshotExpression(SourceTable.SourceColumn column, String quoted) {
        return switch (TypeMapper.mysqlBaseType(column)) {
            // 驱动默认把 TINYINT(1) 当布尔（5 会变成 true）、把 YEAR 当日期：让 MySQL 直接给整数。
            case "tinyint", "year" -> "(" + quoted + " + 0) AS " + quoted;
            // 日期时间一律取 MySQL 自己的文本：不经过任何时区换算，也不受 java.sql.Time 的范围限制。
            case "date", "datetime", "timestamp", "time" -> "CAST(" + quoted + " AS CHAR) AS " + quoted;
            default -> quoted;
        };
    }

    /** 把 {@link #snapshotExpression} 读到的值转成规范值。 */
    public static Object fromSnapshot(SourceTable.SourceColumn column, Object value) {
        if (value == null || column == null) {
            return value;
        }
        String base = TypeMapper.mysqlBaseType(column);
        if (isWideDecimal(base, column) && value instanceof BigDecimal decimal) {
            return decimal.toPlainString();
        }
        return switch (base) {
            case "date" -> parseDate(value.toString());
            case "datetime" -> parseDateTime(value.toString());
            case "timestamp" -> {
                LocalDateTime utc = parseDateTime(value.toString());
                yield utc == null ? null : utc.atOffset(ZoneOffset.UTC);
            }
            case "time" -> value.toString();
            case "bit" -> bits(column, value);
            case "json" -> minifyJson(value.toString());
            default -> value;
        };
    }

    /** 超过 DuckDB DECIMAL 上限（38 位）的定点列：目标是 VARCHAR，值用不带指数的精确文本（与 MySQL 显示一致）。 */
    private static boolean isWideDecimal(String base, SourceTable.SourceColumn column) {
        return ("decimal".equals(base) || "numeric".equals(base) || "dec".equals(base) || "fixed".equals(base))
                && column.size > 38;
    }

    // ------------------------------------------------------------------ binlog

    /** binlog 行事件里的值 → 规范值。 */
    public static Object decode(SourceTable.SourceColumn column, Object value) {
        if (value == null || column == null) {
            return value;
        }
        String definition = column.typeDefinition == null ? "" : column.typeDefinition.trim();
        String upper = definition.toUpperCase(Locale.ROOT);
        String base = TypeMapper.mysqlBaseType(column);
        if (isWideDecimal(base, column) && value instanceof BigDecimal decimal) {
            return decimal.toPlainString();
        }

        switch (base) {
            case "date" -> {
                return value instanceof Long micros ? dateFromMicros(micros) : value;
            }
            case "datetime" -> {
                return value instanceof Long micros ? dateTimeFromMicros(micros) : value;
            }
            case "timestamp" -> {
                if (value instanceof Long micros) {
                    // TIMESTAMP 的最小合法值是 1970-01-01 00:00:01 UTC，0 只可能是零值。
                    LocalDateTime utc = micros == 0 ? null : dateTimeFromMicros(micros);
                    return utc == null ? null : utc.atOffset(ZoneOffset.UTC);
                }
                return value;
            }
            case "time" -> {
                return value.toString();
            }
            case "bit" -> {
                return bits(column, value);
            }
            case "json" -> {
                if (value instanceof byte[] bytes) {
                    try {
                        return JsonBinary.parseAsString(bytes);
                    } catch (Exception e) {
                        return minifyJson(new String(bytes, StandardCharsets.UTF_8));
                    }
                }
                return minifyJson(value.toString());
            }
            default -> {
                // 继续走下面的通用分支
            }
        }

        if (value instanceof byte[] bytes) {
            if (isBinary(base)) {
                return padBinary(column, base, bytes);
            }
            return new String(bytes, charset(column));
        }
        if (value instanceof Number number && upper.contains("UNSIGNED")) {
            return normalizeUnsigned(base, number);
        }
        if ("enum".equals(base)) {
            List<String> members = members(definition);
            int index = value instanceof Number number ? number.intValue() : Integer.parseInt(value.toString());
            return index >= 1 && index <= members.size() ? members.get(index - 1) : "";
        }
        if ("set".equals(base)) {
            long mask = value instanceof Number number ? number.longValue() : Long.parseLong(value.toString());
            List<String> members = members(definition);
            List<String> selected = new ArrayList<>();
            for (int i = 0; i < members.size(); i++) {
                if ((mask & (1L << i)) != 0) {
                    selected.add(members.get(i));
                }
            }
            return String.join(",", selected);
        }
        return value;
    }

    // ------------------------------------------------------------------ temporal

    static LocalDate dateFromMicros(long micros) {
        if (micros == INVALID_TEMPORAL) {
            return null;
        }
        return LocalDate.ofEpochDay(Math.floorDiv(micros, MICROS_PER_DAY));
    }

    static LocalDateTime dateTimeFromMicros(long micros) {
        if (micros == INVALID_TEMPORAL) {
            return null;
        }
        long seconds = Math.floorDiv(micros, MICROS_PER_SECOND);
        int nanos = (int) Math.floorMod(micros, MICROS_PER_SECOND) * 1000;
        return LocalDateTime.ofEpochSecond(seconds, nanos, ZoneOffset.UTC);
    }

    /** {@code yyyy-MM-dd}；零日期和非法日期（宽松 sql_mode 下可写入）返回 null。 */
    static LocalDate parseDate(String text) {
        try {
            return LocalDate.parse(text.trim());
        } catch (DateTimeException e) {
            // 零日期、2024-00-10、ALLOW_INVALID_DATES 下的 2024-02-31：与 binlog 路径一致，记为 NULL。
            return null;
        }
    }

    /** {@code yyyy-MM-dd HH:mm:ss[.ffffff]}；零值返回 null。 */
    static LocalDateTime parseDateTime(String text) {
        try {
            return LocalDateTime.parse(text.trim(), DATE_TIME);
        } catch (DateTimeException e) {
            return null;
        }
    }

    /**
     * MySQL TIME2 的打包值 → {@code [-]HH:MM:SS[.f]} 文本，小数位数等于列的 fsp。
     *
     * @param packed MySQL {@code my_time_packed_from_binary} 的结果：整数部分左移 24 位加微秒
     */
    static String formatTime(long packed, int fsp) {
        boolean negative = packed < 0;
        long value = negative ? -packed : packed;
        long hms = value >> 24;
        long micros = value % (1L << 24);
        long hour = (hms >> 12) % (1L << 10);
        long minute = (hms >> 6) % (1L << 6);
        long second = hms % (1L << 6);
        StringBuilder text = new StringBuilder(16);
        if (negative) {
            text.append('-');
        }
        if (hour < 10) {
            text.append('0');
        }
        text.append(hour).append(':');
        if (minute < 10) {
            text.append('0');
        }
        text.append(minute).append(':');
        if (second < 10) {
            text.append('0');
        }
        text.append(second);
        if (fsp > 0) {
            String fraction = String.format(Locale.ROOT, "%06d", micros);
            text.append('.').append(fraction, 0, Math.min(fsp, 6));
        }
        return text.toString();
    }

    // ------------------------------------------------------------------ other types

    /** BIT(1) → 布尔；BIT(n) → 高位在前、补足 n 位的 0/1 文本。快照给 byte[]，binlog 给 BitSet。 */
    private static Object bits(SourceTable.SourceColumn column, Object value) {
        int width = Math.max(1, column.size);
        if (value instanceof Boolean bool) {
            return width <= 1 ? bool : "0".repeat(width - 1) + (bool ? "1" : "0");
        }
        long number;
        if (value instanceof byte[] bytes) {
            number = 0;
            for (byte b : bytes) {
                number = (number << 8) | (b & 0xFFL);
            }
        } else if (value instanceof BitSet set) {
            number = 0;
            for (int i = set.nextSetBit(0); i >= 0 && i < 64; i = set.nextSetBit(i + 1)) {
                number |= 1L << i;
            }
        } else if (value instanceof Number n) {
            number = n.longValue();
        } else {
            return value;
        }
        if (width <= 1) {
            return number != 0;
        }
        String binary = Long.toBinaryString(number);
        if (binary.length() < width) {
            binary = "0".repeat(width - binary.length()) + binary;
        }
        return binary;
    }

    /** 去掉 JSON 文本里字符串以外的空白：MySQL 的规范文本是 {@code {"a": 1}}，binlog 解码是 {@code {"a":1}}。 */
    static String minifyJson(String json) {
        StringBuilder out = new StringBuilder(json.length());
        boolean inString = false;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inString) {
                out.append(c);
                if (c == '\\' && i + 1 < json.length()) {
                    out.append(json.charAt(++i));
                } else if (c == '"') {
                    inString = false;
                }
            } else if (c == '"') {
                inString = true;
                out.append(c);
            } else if (!Character.isWhitespace(c)) {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static boolean isBinary(String base) {
        return switch (base) {
            case "binary", "varbinary", "tinyblob", "blob", "mediumblob", "longblob", "geometry", "point",
                 "linestring", "polygon", "multipoint", "multilinestring", "multipolygon", "geometrycollection",
                 "geomcollection" -> true;
            default -> false;
        };
    }

    /** binlog 里的 BINARY(n) 会去掉尾部的 0x00，按定义长度补回。 */
    private static Object padBinary(SourceTable.SourceColumn column, String base, byte[] bytes) {
        if ("binary".equals(base) && column.size > bytes.length) {
            byte[] padded = new byte[column.size];
            System.arraycopy(bytes, 0, padded, 0, bytes.length);
            return padded;
        }
        return bytes;
    }

    static Charset charset(SourceTable.SourceColumn column) {
        String name = column.characterSet == null ? "" : column.characterSet.trim().toLowerCase(Locale.ROOT);
        if (name.isEmpty()) {
            return StandardCharsets.UTF_8;
        }
        try {
            return Charset.forName(CHARSETS.getOrDefault(name, name));
        } catch (Exception e) {
            return StandardCharsets.UTF_8;
        }
    }

    private static Object normalizeUnsigned(String base, Number value) {
        long raw = value.longValue();
        return switch (base) {
            case "tinyint" -> (int) (raw & 0xFFL);
            case "smallint" -> (int) (raw & 0xFFFFL);
            case "mediumint" -> (int) (raw & 0xFFFFFFL);
            case "int", "integer" -> raw & 0xFFFFFFFFL;
            case "bigint" -> {
                BigInteger result = BigInteger.valueOf(raw);
                yield raw < 0 ? result.add(BigInteger.ONE.shiftLeft(64)) : result;
            }
            default -> value;
        };
    }

    private static List<String> members(String definition) {
        List<String> result = new ArrayList<>();
        int open = definition.indexOf('(');
        int close = definition.lastIndexOf(')');
        String body = open >= 0 && close > open ? definition.substring(open + 1, close) : definition;
        Matcher matcher = MEMBER.matcher(body);
        while (matcher.find()) {
            result.add(matcher.group(1).replace("''", "'"));
        }
        return result;
    }
}
