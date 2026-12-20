package org.slackerdb.dbsyncer.target;

import org.duckdb.DuckDBAppender;
import org.duckdb.DuckDBConnection;
import org.slackerdb.dbsyncer.model.TargetTable;
import org.slackerdb.dbsyncer.util.SqlIdentifiers;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 用 DuckDB 的 Appender 写行，代替 {@code INSERT ... VALUES (?, ...)}。
 *
 * <p>Appender 不做任何类型转换，值必须正好是列的类型；原来的写法靠 DuckDB 的 {@code CAST(? AS 列类型)}。
 * 为了不改变写进去的值，按一块行里实际的 Java 值选两条路：</p>
 *
 * <ul>
 *   <li><b>直接追加</b>（只用于 {@code INSERT INTO}）：目标表的列与映射的列一一对应，每个值都能不经换算地
 *       写成列的类型（例如 {@code Long} 写 BIGINT、{@code LocalDateTime} 写 TIMESTAMP、标度不超过列标度的
 *       {@code BigDecimal} 写 DECIMAL）。</li>
 *   <li><b>暂存后插入</b>：先追加进一张临时表，列类型就是原来绑定参数时的类型（文本是 VARCHAR、整数是 BIGINT……），
 *       再 {@code INSERT INTO 目标 SELECT CAST(列 AS 目标类型) FROM 临时表}。转换仍由 DuckDB 的 CAST 做，
 *       与原来逐个绑定参数完全相同；PostgreSQL 快照读到的日期时间文本、MySQL 的 TIME 文本、JSON 都走这条路。
 *       {@code INSERT OR REPLACE} 也走这条路。</li>
 * </ul>
 *
 * <p>两条路都表示不了的值（同一列里混着不同的 Java 类型、超过微秒的时间、没见过的类型）返回
 * {@link Path#STATEMENT}，由调用方按原来的 {@code VALUES} 语句写。</p>
 *
 * <p>Appender 追加在连接当前的事务里：调用方的事务回滚时这些行一起回滚。</p>
 */
final class TargetAppender {

    /** 暂存表名：同一连接上只有一个写线程，用完即删；失败时随事务回滚。 */
    private static final String STAGE = "__dbsyncer_stage";
    private static final Pattern DECIMAL = Pattern.compile("DECIMAL\\((\\d+),\\s*(\\d+)\\)");
    private static final Object NO = new Object();

    /** 一块行是怎么写进去的。 */
    enum Path {
        /** Appender 直接追加到目标表 */
        DIRECT,
        /** Appender 追加到临时表，再 INSERT ... SELECT CAST */
        STAGED,
        /** 没有写：值表示不了，调用方按 VALUES 语句写 */
        STATEMENT
    }

    /** 各条路写过的块数（测试用）。 */
    private final Map<Path, Long> counts = new java.util.EnumMap<>(Path.class);

    /** 目标表实际的列（名字、类型，按表里的顺序）；每个写事务开始时、DDL 之后清空。 */
    private final Map<String, List<String[]>> layouts = new HashMap<>();

    /** 表结构可能变了（DDL、新事务）：下次重新读。 */
    void forgetLayouts() {
        layouts.clear();
    }

    long count(Path path) {
        return counts.getOrDefault(path, 0L);
    }

    /**
     * @param prefix {@code "INSERT INTO "} 或 {@code "INSERT OR REPLACE INTO "}
     * @return {@link Path#STATEMENT} 表示这些值不能经 Appender 原样写入，调用方要按 {@code VALUES} 语句写
     */
    Path write(Connection connection, TargetTable target, List<Map<String, Object>> rows, String prefix)
            throws SQLException {
        Path path = writeRows(connection, target, rows, prefix);
        counts.merge(path, 1L, Long::sum);
        return path;
    }

    private Path writeRows(Connection connection, TargetTable target, List<Map<String, Object>> rows, String prefix)
            throws SQLException {
        List<TargetTable.TargetColumn> columns = target.columns;
        if ("INSERT INTO ".equals(prefix)) {
            Object[][] direct = direct(layout(connection, target), columns, rows);
            if (direct != null) {
                try (DuckDBAppender appender = duck(connection).createAppender(
                        catalogOf(connection, target), target.schema, target.table)) {
                    appendRows(appender, kinds(layout(connection, target)), direct);
                }
                return Path.DIRECT;
            }
        }
        Staged staged = staged(columns, rows);
        if (staged == null) {
            return Path.STATEMENT;
        }
        StringBuilder create = new StringBuilder("CREATE OR REPLACE TEMP TABLE ").append(STAGE).append(" (");
        for (int c = 0; c < columns.size(); c++) {
            create.append(c > 0 ? ", " : "").append(SqlIdentifiers.quote(columns.get(c).name())).append(' ')
                    .append(staged.types[c]);
        }
        create.append(')');
        try (Statement statement = connection.createStatement()) {
            statement.execute(create.toString());
        }
        try (DuckDBAppender appender = duck(connection).createAppender("temp", "main", STAGE)) {
            appendRows(appender, staged.kinds, staged.values);
        }
        StringBuilder insert = new StringBuilder(prefix).append(target.qualifiedName()).append(" (");
        for (int c = 0; c < columns.size(); c++) {
            insert.append(c > 0 ? "," : "").append(SqlIdentifiers.quote(columns.get(c).name()));
        }
        insert.append(") SELECT ");
        for (int c = 0; c < columns.size(); c++) {
            insert.append(c > 0 ? "," : "").append("CAST(s.").append(SqlIdentifiers.quote(columns.get(c).name()))
                    .append(" AS ").append(columns.get(c).duckType()).append(')');
        }
        insert.append(" FROM temp.main.").append(STAGE).append(" AS s");
        try (Statement statement = connection.createStatement()) {
            statement.execute(insert.toString());
            statement.execute("DROP TABLE temp.main." + STAGE);
        }
        return Path.STAGED;
    }

    // ------------------------------------------------------------------ 直接追加

    private enum Kind {
        BOOLEAN, TINYINT, SMALLINT, INTEGER, BIGINT, HUGEINT, FLOAT, DOUBLE, DECIMAL, VARCHAR, BLOB, DATE,
        TIMESTAMP, TIMESTAMPTZ, UUID
    }

    private static Kind kindOf(String type) {
        String upper = type.toUpperCase(Locale.ROOT).trim();
        if (DECIMAL.matcher(upper).matches()) {
            return Kind.DECIMAL;
        }
        return switch (upper) {
            case "BOOLEAN" -> Kind.BOOLEAN;
            case "TINYINT" -> Kind.TINYINT;
            case "SMALLINT" -> Kind.SMALLINT;
            case "INTEGER" -> Kind.INTEGER;
            case "BIGINT" -> Kind.BIGINT;
            case "HUGEINT" -> Kind.HUGEINT;
            case "FLOAT" -> Kind.FLOAT;
            case "DOUBLE" -> Kind.DOUBLE;
            case "VARCHAR" -> Kind.VARCHAR;
            case "BLOB" -> Kind.BLOB;
            case "DATE" -> Kind.DATE;
            case "TIMESTAMP" -> Kind.TIMESTAMP;
            case "TIMESTAMP WITH TIME ZONE" -> Kind.TIMESTAMPTZ;
            case "UUID" -> Kind.UUID;
            default -> null;
        };
    }

    private static Kind[] kinds(List<String[]> layout) {
        Kind[] kinds = new Kind[layout.size()];
        for (int c = 0; c < kinds.length; c++) {
            kinds[c] = kindOf(layout.get(c)[1]);
        }
        return kinds;
    }

    /** 每个值都能原样写成表里列的类型时返回换算好的值，否则 null。 */
    private static Object[][] direct(List<String[]> layout, List<TargetTable.TargetColumn> columns,
                                     List<Map<String, Object>> rows) {
        if (layout.size() != columns.size()) {
            return null;
        }
        Kind[] kinds = new Kind[columns.size()];
        int[][] decimals = new int[columns.size()][];
        for (int c = 0; c < columns.size(); c++) {
            if (!layout.get(c)[0].equalsIgnoreCase(columns.get(c).name())) {
                return null;
            }
            kinds[c] = kindOf(layout.get(c)[1]);
            if (kinds[c] == null) {
                return null;
            }
            if (kinds[c] == Kind.DECIMAL) {
                Matcher m = DECIMAL.matcher(layout.get(c)[1].toUpperCase(Locale.ROOT).trim());
                m.matches();
                decimals[c] = new int[]{Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))};
            }
        }
        Object[][] values = new Object[rows.size()][];
        for (int r = 0; r < rows.size(); r++) {
            Map<String, Object> row = rows.get(r);
            Object[] converted = new Object[columns.size()];
            for (int c = 0; c < columns.size(); c++) {
                Object value = convert(kinds[c], decimals[c], row.get(columns.get(c).name()));
                if (value == NO) {
                    return null;
                }
                converted[c] = value;
            }
            values[r] = converted;
        }
        return values;
    }

    /** 不经换算就能写成 {@code kind} 的值；否则 {@link #NO}。 */
    private static Object convert(Kind kind, int[] decimal, Object value) {
        if (value == null) {
            return null;
        }
        return switch (kind) {
            case BOOLEAN -> value instanceof Boolean ? value : NO;
            case TINYINT -> integral(value, Byte.MIN_VALUE, Byte.MAX_VALUE);
            case SMALLINT -> integral(value, Short.MIN_VALUE, Short.MAX_VALUE);
            case INTEGER -> integral(value, Integer.MIN_VALUE, Integer.MAX_VALUE);
            case BIGINT -> integral(value, Long.MIN_VALUE, Long.MAX_VALUE);
            case HUGEINT -> {
                Object small = integral(value, Long.MIN_VALUE, Long.MAX_VALUE);
                if (small != NO) {
                    yield BigInteger.valueOf((Long) small);
                }
                yield value instanceof BigInteger big && big.bitLength() <= 127 ? big : NO;
            }
            case FLOAT -> value instanceof Float ? value : NO;
            case DOUBLE -> switch (value) {
                case Double d -> d;
                case Float f -> (double) f;
                case Byte b -> (double) b;
                case Short s -> (double) s;
                case Integer i -> (double) i;
                case Long l -> (double) l;
                default -> NO;
            };
            case DECIMAL -> decimal(value, decimal[0], decimal[1]);
            case VARCHAR -> switch (value) {
                // 与原来绑定参数时一样：这几种都按 toString 的文本写
                case String s -> s;
                case Character ch -> ch.toString();
                case UUID uuid -> uuid.toString();
                case LocalTime time -> time.toString();
                default -> NO;
            };
            case BLOB -> value instanceof byte[] ? value : NO;
            case DATE -> value instanceof LocalDate ? value : NO;
            case TIMESTAMP -> value instanceof LocalDateTime t && t.getNano() % 1000 == 0 ? value : NO;
            case TIMESTAMPTZ -> value instanceof OffsetDateTime t && t.getNano() % 1000 == 0 ? value : NO;
            case UUID -> value instanceof UUID ? value : NO;
        };
    }

    private static Object integral(Object value, long min, long max) {
        long v;
        switch (value) {
            case Byte b -> v = b;
            case Short s -> v = s;
            case Integer i -> v = i;
            case Long l -> v = l;
            default -> {
                return NO;
            }
        }
        return v < min || v > max ? NO : (Object) v;
    }

    /** 标度不超过列的标度、整数位放得下：补零到列的标度（不舍入）。放不下的交给 CAST，报错与原来一致。 */
    private static Object decimal(Object value, int precision, int scale) {
        BigDecimal d;
        switch (value) {
            case BigDecimal b -> d = b;
            case Byte b -> d = BigDecimal.valueOf(b);
            case Short s -> d = BigDecimal.valueOf(s);
            case Integer i -> d = BigDecimal.valueOf(i);
            case Long l -> d = BigDecimal.valueOf(l);
            default -> {
                return NO;
            }
        }
        if (d.scale() > scale) {
            return NO;
        }
        BigDecimal scaled = d.setScale(scale);
        return scaled.unscaledValue().abs().compareTo(BigInteger.TEN.pow(precision)) < 0 ? scaled : NO;
    }

    // ------------------------------------------------------------------ 暂存

    private record Staged(String[] types, Kind[] kinds, Object[][] values) {
    }

    /**
     * 暂存表每列的类型取原来绑定参数时的类型，值原样写入，之后由 CAST 转成目标类型。
     * 一列里混着不同的 Java 类型（整数之间除外）时返回 null。
     */
    private static Staged staged(List<TargetTable.TargetColumn> columns, List<Map<String, Object>> rows) {
        int n = columns.size();
        String[] types = new String[n];
        Kind[] kinds = new Kind[n];
        Object[][] values = new Object[rows.size()][n];
        for (int c = 0; c < n; c++) {
            String name = columns.get(c).name();
            Class<?> seen = null;
            Integer decimalScale = null;
            boolean wideDecimal = false;
            for (Map<String, Object> row : rows) {
                Object value = row.get(name);
                if (value == null) {
                    continue;
                }
                Class<?> group = groupOf(value);
                if (group == null || (seen != null && seen != group)) {
                    return null;
                }
                seen = group;
                if (value instanceof BigDecimal d) {
                    // 原来：38 位以内按 DECIMAL(精度, 标度) 绑定，更宽的按文本绑定；同一列要么全是前者、要么全是后者
                    boolean wide = d.precision() > 38;
                    if (d.scale() < 0 || (decimalScale != null && (wide != wideDecimal
                            || (!wide && d.scale() != decimalScale)))) {
                        return null;
                    }
                    wideDecimal = wide;
                    decimalScale = d.scale();
                } else if (value instanceof LocalDateTime t && t.getNano() % 1000 != 0
                        || value instanceof OffsetDateTime o && o.getNano() % 1000 != 0) {
                    return null;
                }
            }
            if (seen == null || seen == String.class) {
                types[c] = "VARCHAR";
                kinds[c] = Kind.VARCHAR;
            } else if (seen == Long.class) {
                types[c] = "BIGINT";
                kinds[c] = Kind.BIGINT;
            } else if (seen == Float.class) {
                types[c] = "FLOAT";
                kinds[c] = Kind.FLOAT;
            } else if (seen == Double.class) {
                types[c] = "DOUBLE";
                kinds[c] = Kind.DOUBLE;
            } else if (seen == Boolean.class) {
                types[c] = "BOOLEAN";
                kinds[c] = Kind.BOOLEAN;
            } else if (seen == byte[].class) {
                types[c] = "BLOB";
                kinds[c] = Kind.BLOB;
            } else if (seen == LocalDate.class) {
                types[c] = "DATE";
                kinds[c] = Kind.DATE;
            } else if (seen == LocalDateTime.class) {
                types[c] = "TIMESTAMP";
                kinds[c] = Kind.TIMESTAMP;
            } else if (seen == OffsetDateTime.class) {
                types[c] = "TIMESTAMP WITH TIME ZONE";
                kinds[c] = Kind.TIMESTAMPTZ;
            } else if (seen == BigDecimal.class && !wideDecimal) {
                types[c] = "DECIMAL(38," + decimalScale + ")";
                kinds[c] = Kind.DECIMAL;
            } else {
                // 超过 38 位的 BigDecimal：原来就按 toPlainString 的文本绑定
                types[c] = "VARCHAR";
                kinds[c] = Kind.VARCHAR;
            }
            for (int r = 0; r < rows.size(); r++) {
                values[r][c] = stagedValue(kinds[c], rows.get(r).get(name));
            }
        }
        return new Staged(types, kinds, values);
    }

    /** 原来 {@code bind} 绑定成同一种参数类型的值归为一组；不认识的类型返回 null。 */
    private static Class<?> groupOf(Object value) {
        return switch (value) {
            case String ignored -> String.class;
            case Character ignored -> String.class;
            case UUID ignored -> String.class;
            case LocalTime ignored -> String.class;
            case BigInteger ignored -> String.class;
            case Byte ignored -> Long.class;
            case Short ignored -> Long.class;
            case Integer ignored -> Long.class;
            case Long ignored -> Long.class;
            case Float ignored -> Float.class;
            case Double ignored -> Double.class;
            case Boolean ignored -> Boolean.class;
            case byte[] ignored -> byte[].class;
            case LocalDate ignored -> LocalDate.class;
            case LocalDateTime ignored -> LocalDateTime.class;
            case OffsetDateTime ignored -> OffsetDateTime.class;
            case BigDecimal ignored -> BigDecimal.class;
            default -> null;
        };
    }

    private static Object stagedValue(Kind kind, Object value) {
        if (value == null) {
            return null;
        }
        return switch (kind) {
            case VARCHAR -> value instanceof BigDecimal d ? d.toPlainString() : value.toString();
            case BIGINT -> ((Number) value).longValue();
            default -> value;
        };
    }

    // ------------------------------------------------------------------ 追加

    private static void appendRows(DuckDBAppender appender, Kind[] kinds, Object[][] rows) throws SQLException {
        for (Object[] row : rows) {
            appender.beginRow();
            for (int c = 0; c < kinds.length; c++) {
                append(appender, kinds[c], row[c]);
            }
            appender.endRow();
        }
    }

    private static void append(DuckDBAppender appender, Kind kind, Object value) throws SQLException {
        if (value == null) {
            appender.appendNull();
            return;
        }
        switch (kind) {
            case BOOLEAN -> appender.append((boolean) (Boolean) value);
            case TINYINT -> appender.append((byte) (long) (Long) value);
            case SMALLINT -> appender.append((short) (long) (Long) value);
            case INTEGER -> appender.append((int) (long) (Long) value);
            case BIGINT -> appender.append((long) (Long) value);
            case HUGEINT -> appender.append((BigInteger) value);
            case FLOAT -> appender.append((float) (Float) value);
            case DOUBLE -> appender.append((double) (Double) value);
            case DECIMAL -> appender.append((BigDecimal) value);
            case VARCHAR -> appender.append((String) value);
            // BLOB 用 append(byte[])；appendByteArray 是给 ARRAY/LIST 的
            case BLOB -> appender.append((byte[]) value);
            case DATE -> appender.appendEpochDays((int) ((LocalDate) value).toEpochDay());
            // 时间按微秒原样写，不经过 JVM 时区
            case TIMESTAMP -> appender.appendEpochMicros(micros((LocalDateTime) value));
            case TIMESTAMPTZ -> appender.appendEpochMicros(
                    micros(((OffsetDateTime) value).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime()));
            case UUID -> appender.append((UUID) value);
        }
    }

    private static long micros(LocalDateTime t) {
        return Math.addExact(Math.multiplyExact(t.toEpochSecond(ZoneOffset.UTC), 1_000_000L), t.getNano() / 1000);
    }

    // ------------------------------------------------------------------ 表结构

    private List<String[]> layout(Connection connection, TargetTable target) throws SQLException {
        String key = target.qualifiedName();
        List<String[]> cached = layouts.get(key);
        if (cached != null) {
            return cached;
        }
        List<String[]> columns = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT column_name, data_type FROM duckdb_columns()"
                        + " WHERE database_name = coalesce(?, current_database()) AND schema_name = ?"
                        + " AND table_name = ? ORDER BY column_index")) {
            statement.setString(1, target.catalog);
            statement.setString(2, target.schema);
            statement.setString(3, target.table);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    columns.add(new String[]{rs.getString(1), rs.getString(2)});
                }
            }
        }
        layouts.put(key, columns);
        return columns;
    }

    private static String catalogOf(Connection connection, TargetTable target) throws SQLException {
        if (target.catalog != null) {
            return target.catalog;
        }
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT current_database()")) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static DuckDBConnection duck(Connection connection) throws SQLException {
        return connection instanceof DuckDBConnection duck ? duck : connection.unwrap(DuckDBConnection.class);
    }
}
