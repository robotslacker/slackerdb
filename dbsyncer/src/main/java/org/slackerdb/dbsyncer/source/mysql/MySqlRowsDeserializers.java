package org.slackerdb.dbsyncer.source.mysql;

import com.github.shyiko.mysql.binlog.event.EventType;
import com.github.shyiko.mysql.binlog.event.TableMapEventData;
import com.github.shyiko.mysql.binlog.event.deserialization.DeleteRowsEventDataDeserializer;
import com.github.shyiko.mysql.binlog.event.deserialization.EventDeserializer;
import com.github.shyiko.mysql.binlog.event.deserialization.UpdateRowsEventDataDeserializer;
import com.github.shyiko.mysql.binlog.event.deserialization.WriteRowsEventDataDeserializer;
import com.github.shyiko.mysql.binlog.io.ByteArrayInputStream;

import java.io.IOException;
import java.io.Serializable;
import java.lang.reflect.Field;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.Map;

/**
 * binlog 事件反序列化器的装配：日期时间按微秒整数解码，TIME 自己解码。
 *
 * <p>mysql-binlog-connector-java 自带的解码有两个问题，这里按 MySQL 源码的存储格式重新解码：</p>
 * <ul>
 *   <li>{@code deserializeTimeV2} 跳过了 TIME2 的符号位，负的 TIME（MySQL 允许 {@code -838:59:59}
 *       到 {@code 838:59:59}）会被解成错误的正值 → 直接产出 MySQL 的文本形式；</li>
 *   <li>DATE / DATETIME2 经 {@code java.util.Calendar} 换算，1582 年以前按儒略历计算，
 *       与 MySQL（前推格里历）差若干天 → 直接产出 {@link LocalDate} / {@link LocalDateTime}，
 *       零日期和非法日期为 {@code null}。</li>
 * </ul>
 *
 * <p>行事件反序列化器需要和库共用同一份 {@code tableId → TABLE_MAP} 映射；库没有公开访问方式，
 * 只能反射读取。依赖版本在根 POM 锁定，字段不存在时作业启动直接失败（不会静默退回有问题的解码）。</p>
 */
final class MySqlRowsDeserializers {

    private static final long TIMEF_INT_OFS = 0x800000L;
    private static final long TIMEF_OFS = 0x800000000000L;
    private static final long DATETIMEF_INT_OFS = 0x8000000000L;

    private MySqlRowsDeserializers() {
    }

    static EventDeserializer create() {
        EventDeserializer deserializer = new EventDeserializer();
        Map<Long, TableMapEventData> tables = tableMaps(deserializer);
        deserializer.setEventDataDeserializer(EventType.WRITE_ROWS, new Write(tables));
        deserializer.setEventDataDeserializer(EventType.EXT_WRITE_ROWS,
                new Write(tables).setMayContainExtraInformation(true));
        deserializer.setEventDataDeserializer(EventType.UPDATE_ROWS, new Update(tables));
        deserializer.setEventDataDeserializer(EventType.EXT_UPDATE_ROWS,
                new Update(tables).setMayContainExtraInformation(true));
        deserializer.setEventDataDeserializer(EventType.DELETE_ROWS, new Delete(tables));
        deserializer.setEventDataDeserializer(EventType.EXT_DELETE_ROWS,
                new Delete(tables).setMayContainExtraInformation(true));
        // 兼容模式要在注册之后设置：它只作用于已注册的行事件反序列化器。
        deserializer.setCompatibilityMode(
                EventDeserializer.CompatibilityMode.DATE_AND_TIME_AS_LONG_MICRO,
                EventDeserializer.CompatibilityMode.INVALID_DATE_AND_TIME_AS_MIN_VALUE,
                EventDeserializer.CompatibilityMode.CHAR_AND_BINARY_AS_BYTE_ARRAY);
        return deserializer;
    }

    @SuppressWarnings("unchecked")
    private static Map<Long, TableMapEventData> tableMaps(EventDeserializer deserializer) {
        try {
            Field field = EventDeserializer.class.getDeclaredField("tableMapEventByTableId");
            field.setAccessible(true);
            return (Map<Long, TableMapEventData>) field.get(deserializer);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IllegalStateException("unsupported mysql-binlog-connector-java version: cannot access"
                    + " EventDeserializer.tableMapEventByTableId", e);
        }
    }

    /**
     * TIME2 → 打包值（整数部分左移 24 位加微秒），与 MySQL {@code my_time_packed_from_binary} 一致。
     *
     * @param fsp 列的小数秒位数（TABLE_MAP 元数据）
     */
    static long time2Packed(int fsp, byte[] bytes) {
        long intPart = bigEndian(bytes, 0, 3) - TIMEF_INT_OFS;
        switch (fsp) {
            case 1, 2 -> {
                long frac = bytes[3] & 0xFFL;
                if (intPart < 0 && frac != 0) {
                    intPart++;
                    frac -= 0x100;
                }
                return (intPart << 24) + frac * 10_000L;
            }
            case 3, 4 -> {
                long frac = bigEndian(bytes, 3, 2);
                if (intPart < 0 && frac != 0) {
                    intPart++;
                    frac -= 0x10000;
                }
                return (intPart << 24) + frac * 100L;
            }
            case 5, 6 -> {
                return bigEndian(bytes, 0, 6) - TIMEF_OFS;
            }
            default -> {
                return intPart << 24;
            }
        }
    }

    /** DATE：3 字节小端，{@code day:5 | month:4 | year:15}。 */
    static LocalDate date(int packed) {
        int day = packed & 31;
        int month = (packed >> 5) & 15;
        int year = packed >> 9;
        return validDate(year, month, day) ? LocalDate.of(year, month, day) : null;
    }

    /** DATETIME2：5 字节大端整数部分 + fsp 小数部分，见 MySQL {@code TIME_from_longlong_datetime_packed}。 */
    static LocalDateTime dateTime2(int fsp, byte[] bytes) {
        long intPart = bigEndian(bytes, 0, 5) - DATETIMEF_INT_OFS;
        long micros = switch (fsp) {
            case 1, 2 -> (bytes[5] & 0xFFL) * 10_000L;
            case 3, 4 -> bigEndian(bytes, 5, 2) * 100L;
            case 5, 6 -> bigEndian(bytes, 5, 3);
            default -> 0L;
        };
        long ymd = intPart >> 17;
        long ym = ymd >> 5;
        long hms = intPart % (1L << 17);
        int day = (int) (ymd % (1L << 5));
        int month = (int) (ym % 13);
        int year = (int) (ym / 13);
        int second = (int) (hms % (1L << 6));
        int minute = (int) ((hms >> 6) % (1L << 6));
        int hour = (int) (hms >> 12);
        if (!validDate(year, month, day) || hour > 23 || minute > 59 || second > 59) {
            return null;
        }
        return LocalDateTime.of(year, month, day, hour, minute, second, (int) micros * 1000);
    }

    /** 零日期、含零的月/日、{@code ALLOW_INVALID_DATES} 下的 2 月 31 日等一律视为非法。 */
    private static boolean validDate(int year, int month, int day) {
        if (year < 1 || month < 1 || month > 12 || day < 1) {
            return false;
        }
        return day <= YearMonth.of(year, month).lengthOfMonth();
    }

    private static long bigEndian(byte[] bytes, int offset, int length) {
        long result = 0;
        for (int i = offset; i < offset + length; i++) {
            result = (result << 8) | (bytes[i] & 0xFFL);
        }
        return result;
    }

    private static Serializable date(ByteArrayInputStream inputStream) throws IOException {
        return date(inputStream.readInteger(3));
    }

    private static Serializable dateTime2(int meta, ByteArrayInputStream inputStream) throws IOException {
        int fsp = Math.max(0, Math.min(meta, 6));
        return dateTime2(fsp, inputStream.read(5 + (fsp + 1) / 2));
    }

    private static Serializable time2(int meta, ByteArrayInputStream inputStream) throws IOException {
        int fsp = Math.max(0, Math.min(meta, 6));
        byte[] bytes = inputStream.read(3 + (fsp + 1) / 2);
        return MySqlValueDecoder.formatTime(time2Packed(fsp, bytes), fsp);
    }

    private static final class Write extends WriteRowsEventDataDeserializer {
        Write(Map<Long, TableMapEventData> tables) {
            super(tables);
        }

        @Override
        protected Serializable deserializeTimeV2(int meta, ByteArrayInputStream inputStream) throws IOException {
            return time2(meta, inputStream);
        }

        @Override
        protected Serializable deserializeDate(ByteArrayInputStream inputStream) throws IOException {
            return date(inputStream);
        }

        @Override
        protected Serializable deserializeDatetimeV2(int meta, ByteArrayInputStream inputStream)
                throws IOException {
            return dateTime2(meta, inputStream);
        }
    }

    private static final class Update extends UpdateRowsEventDataDeserializer {
        Update(Map<Long, TableMapEventData> tables) {
            super(tables);
        }

        @Override
        protected Serializable deserializeTimeV2(int meta, ByteArrayInputStream inputStream) throws IOException {
            return time2(meta, inputStream);
        }

        @Override
        protected Serializable deserializeDate(ByteArrayInputStream inputStream) throws IOException {
            return date(inputStream);
        }

        @Override
        protected Serializable deserializeDatetimeV2(int meta, ByteArrayInputStream inputStream)
                throws IOException {
            return dateTime2(meta, inputStream);
        }
    }

    private static final class Delete extends DeleteRowsEventDataDeserializer {
        Delete(Map<Long, TableMapEventData> tables) {
            super(tables);
        }

        @Override
        protected Serializable deserializeTimeV2(int meta, ByteArrayInputStream inputStream) throws IOException {
            return time2(meta, inputStream);
        }

        @Override
        protected Serializable deserializeDate(ByteArrayInputStream inputStream) throws IOException {
            return date(inputStream);
        }

        @Override
        protected Serializable deserializeDatetimeV2(int meta, ByteArrayInputStream inputStream)
                throws IOException {
            return dateTime2(meta, inputStream);
        }
    }
}
