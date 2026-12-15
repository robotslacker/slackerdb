package org.slackerdb.dbflink.sinker.copy;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Locale;
import java.util.UUID;

/**
 * Builds a {@link ColumnEncoder} for a DuckDB column type, matching the SlackerDB binary COPY
 * decoder field by field.
 *
 * <p>Wire formats (PostgreSQL binary send functions):</p>
 * <ul>
 *   <li>BOOLEAN: 1 byte; TINYINT/UTINYINT/SMALLINT: int2 (PostgreSQL has no int1);
 *       USMALLINT/INTEGER: int4; UINTEGER/BIGINT: int8; UBIGINT/HUGEINT/UHUGEINT/DECIMAL: numeric</li>
 *   <li>FLOAT: float4; DOUBLE: float8; VARCHAR/JSON: UTF-8; BLOB: raw bytes; UUID: 16 bytes</li>
 *   <li>DATE: int4 days since 2000-01-01; TIME: int8 microseconds of the day;
 *       TIMESTAMP*: int8 microseconds since 2000-01-01 (wall clock);
 *       TIMESTAMPTZ: int8 microseconds since 2000-01-01 UTC</li>
 * </ul>
 */
public final class ColumnEncoders {

    /** 2000-01-01 as epoch day / epoch second. */
    static final long PG_EPOCH_DAY = 10957L;
    static final long PG_EPOCH_SECOND = 946_684_800L;

    private ColumnEncoders() {
    }

    /**
     * @param column   column name, only used in error messages
     * @param duckType {@code data_type} from {@code information_schema.columns}
     * @throws IllegalArgumentException if the type cannot be written through binary COPY
     */
    public static ColumnEncoder forType(String column, String duckType) {
        String t = duckType.trim().toUpperCase(Locale.ROOT);
        if (t.startsWith("DECIMAL") || t.startsWith("NUMERIC")) {
            return (v, out) -> PgNumeric.write(toBigDecimal(column, v), out);
        }
        switch (t) {
            case "BOOLEAN":
            case "BOOL":
                return (v, out) -> {
                    out.writeInt(1);
                    out.writeByte(toBoolean(column, v) ? 1 : 0);
                };
            case "TINYINT":
                return int2(column, -128, 127);
            case "UTINYINT":
                return int2(column, 0, 255);
            case "SMALLINT":
                return int2(column, Short.MIN_VALUE, Short.MAX_VALUE);
            case "USMALLINT":
                return int4(column, 0, 65535);
            case "INTEGER":
                return int4(column, Integer.MIN_VALUE, Integer.MAX_VALUE);
            case "UINTEGER":
                return int8(column, 0, 4_294_967_295L);
            case "BIGINT":
                return int8(column, Long.MIN_VALUE, Long.MAX_VALUE);
            case "UBIGINT":
            case "HUGEINT":
            case "UHUGEINT":
                // range checks are done by the server, which knows the exact limits
                return (v, out) -> PgNumeric.write(new BigDecimal(toBigInteger(column, v)), out);
            case "FLOAT":
            case "REAL":
                return (v, out) -> {
                    out.writeInt(4);
                    out.writeInt(Float.floatToIntBits(toNumber(column, v).floatValue()));
                };
            case "DOUBLE":
                return (v, out) -> {
                    out.writeInt(8);
                    out.writeLong(Double.doubleToLongBits(toNumber(column, v).doubleValue()));
                };
            case "VARCHAR":
            case "JSON":
                return (v, out) -> out.writeField(v.toString().getBytes(StandardCharsets.UTF_8));
            case "BLOB":
                return (v, out) -> {
                    if (!(v instanceof byte[])) {
                        throw mismatch(column, "BLOB", v);
                    }
                    out.writeField((byte[]) v);
                };
            case "UUID":
                return (v, out) -> {
                    UUID u = v instanceof UUID ? (UUID) v : parseUuid(column, v);
                    out.writeInt(16);
                    out.writeLong(u.getMostSignificantBits());
                    out.writeLong(u.getLeastSignificantBits());
                };
            case "DATE":
                return (v, out) -> {
                    out.writeInt(4);
                    out.writeInt(Math.toIntExact(toLocalDate(column, v).toEpochDay() - PG_EPOCH_DAY));
                };
            case "TIME":
                return (v, out) -> {
                    out.writeInt(8);
                    out.writeLong(toLocalTime(column, v).toNanoOfDay() / 1_000L);
                };
            case "TIMESTAMP":
            case "DATETIME":
            case "TIMESTAMP_S":
            case "TIMESTAMP_MS":
            case "TIMESTAMP_NS":
                return (v, out) -> {
                    LocalDateTime ldt = toLocalDateTime(column, v);
                    out.writeInt(8);
                    out.writeLong(micros(ldt.toEpochSecond(ZoneOffset.UTC), ldt.getNano()));
                };
            case "TIMESTAMP WITH TIME ZONE":
            case "TIMESTAMPTZ":
                return (v, out) -> {
                    Instant instant = toInstant(column, v);
                    out.writeInt(8);
                    out.writeLong(micros(instant.getEpochSecond(), instant.getNano()));
                };
            default:
                throw new IllegalArgumentException("Column [" + column + "] has type [" + duckType
                        + "], which dbflink-sinker cannot write (SlackerDB binary COPY does not support it).");
        }
    }

    private static long micros(long epochSecond, int nano) {
        return Math.addExact(Math.multiplyExact(epochSecond - PG_EPOCH_SECOND, 1_000_000L), nano / 1_000L);
    }

    private static ColumnEncoder int2(String column, long min, long max) {
        return (v, out) -> {
            long x = toLong(column, v, min, max);
            out.writeInt(2);
            out.writeShort((int) x);
        };
    }

    private static ColumnEncoder int4(String column, long min, long max) {
        return (v, out) -> {
            long x = toLong(column, v, min, max);
            out.writeInt(4);
            out.writeInt((int) x);
        };
    }

    private static ColumnEncoder int8(String column, long min, long max) {
        return (v, out) -> {
            long x = toLong(column, v, min, max);
            out.writeInt(8);
            out.writeLong(x);
        };
    }

    // ------------------------------------------------------------------ conversions

    private static IllegalArgumentException mismatch(String column, String type, Object v) {
        return new IllegalArgumentException("Column [" + column + "] (" + type + ") cannot take a value of type "
                + v.getClass().getName() + ": " + v);
    }

    private static Number toNumber(String column, Object v) {
        if (v instanceof Number) {
            return (Number) v;
        }
        throw mismatch(column, "number", v);
    }

    private static long toLong(String column, Object v, long min, long max) {
        long x;
        if (v instanceof Long || v instanceof Integer || v instanceof Short || v instanceof Byte) {
            x = ((Number) v).longValue();
        } else if (v instanceof BigInteger) {
            x = ((BigInteger) v).longValueExact();
        } else if (v instanceof BigDecimal) {
            x = ((BigDecimal) v).longValueExact();
        } else {
            throw mismatch(column, "integer", v);
        }
        if (x < min || x > max) {
            throw new IllegalArgumentException("Column [" + column + "]: value " + x + " is out of range "
                    + min + ".." + max);
        }
        return x;
    }

    private static BigInteger toBigInteger(String column, Object v) {
        if (v instanceof BigInteger) {
            return (BigInteger) v;
        }
        if (v instanceof BigDecimal) {
            return ((BigDecimal) v).toBigIntegerExact();
        }
        if (v instanceof Long || v instanceof Integer || v instanceof Short || v instanceof Byte) {
            return BigInteger.valueOf(((Number) v).longValue());
        }
        throw mismatch(column, "integer", v);
    }

    private static BigDecimal toBigDecimal(String column, Object v) {
        if (v instanceof BigDecimal) {
            return (BigDecimal) v;
        }
        if (v instanceof BigInteger) {
            return new BigDecimal((BigInteger) v);
        }
        if (v instanceof Long || v instanceof Integer || v instanceof Short || v instanceof Byte) {
            return BigDecimal.valueOf(((Number) v).longValue());
        }
        if (v instanceof Double || v instanceof Float) {
            return BigDecimal.valueOf(((Number) v).doubleValue());
        }
        throw mismatch(column, "DECIMAL", v);
    }

    private static boolean toBoolean(String column, Object v) {
        if (v instanceof Boolean) {
            return (Boolean) v;
        }
        throw mismatch(column, "BOOLEAN", v);
    }

    private static UUID parseUuid(String column, Object v) {
        if (v instanceof String) {
            return UUID.fromString((String) v);
        }
        throw mismatch(column, "UUID", v);
    }

    private static LocalDate toLocalDate(String column, Object v) {
        if (v instanceof LocalDate) {
            return (LocalDate) v;
        }
        if (v instanceof java.sql.Date) {
            return ((java.sql.Date) v).toLocalDate();
        }
        throw mismatch(column, "DATE", v);
    }

    private static LocalTime toLocalTime(String column, Object v) {
        if (v instanceof LocalTime) {
            return (LocalTime) v;
        }
        if (v instanceof java.sql.Time) {
            return ((java.sql.Time) v).toLocalTime();
        }
        throw mismatch(column, "TIME", v);
    }

    private static LocalDateTime toLocalDateTime(String column, Object v) {
        if (v instanceof LocalDateTime) {
            return (LocalDateTime) v;
        }
        if (v instanceof java.sql.Timestamp) {
            return ((java.sql.Timestamp) v).toLocalDateTime();
        }
        throw mismatch(column, "TIMESTAMP", v);
    }

    private static Instant toInstant(String column, Object v) {
        if (v instanceof Instant) {
            return (Instant) v;
        }
        if (v instanceof OffsetDateTime) {
            return ((OffsetDateTime) v).toInstant();
        }
        if (v instanceof ZonedDateTime) {
            return ((ZonedDateTime) v).toInstant();
        }
        if (v instanceof java.sql.Timestamp) {
            return ((java.sql.Timestamp) v).toInstant();
        }
        throw mismatch(column, "TIMESTAMPTZ", v);
    }
}
