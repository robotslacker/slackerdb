package org.slackerdb.dbflink.sinker.table;

import org.apache.flink.table.data.DecimalData;
import org.apache.flink.table.data.RowData;
import org.apache.flink.table.data.StringData;
import org.apache.flink.table.data.TimestampData;
import org.apache.flink.table.types.logical.LogicalType;
import org.apache.flink.types.RowKind;
import org.slackerdb.dbflink.sinker.RecordConverter;

import java.io.Serializable;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

/** Converts Flink's internal {@link RowData} into the plain Java values the COPY encoders take. */
final class RowDataConverter implements RecordConverter<RowData> {
    private static final long serialVersionUID = 1L;

    private final FieldConverter[] fields;

    RowDataConverter(List<LogicalType> types) {
        fields = new FieldConverter[types.size()];
        for (int i = 0; i < fields.length; i++) {
            fields[i] = converter(types.get(i), i);
        }
    }

    @Override
    public Object[] toFields(RowData row) {
        Object[] out = new Object[fields.length];
        for (int i = 0; i < fields.length; i++) {
            out[i] = row.isNullAt(i) ? null : fields[i].get(row);
        }
        return out;
    }

    @Override
    public RowKind kind(RowData row) {
        return row.getRowKind();
    }

    /** Fails at planning time for types the sink cannot write. */
    static void checkSupported(String column, LogicalType type) {
        converter(type, 0);
    }

    private interface FieldConverter extends Serializable {
        Object get(RowData row);
    }

    private static FieldConverter converter(LogicalType type, int pos) {
        switch (type.getTypeRoot()) {
            case BOOLEAN:
                return r -> r.getBoolean(pos);
            case TINYINT:
                return r -> r.getByte(pos);
            case SMALLINT:
                return r -> r.getShort(pos);
            case INTEGER:
                return r -> r.getInt(pos);
            case BIGINT:
                return r -> r.getLong(pos);
            case FLOAT:
                return r -> r.getFloat(pos);
            case DOUBLE:
                return r -> r.getDouble(pos);
            case CHAR:
            case VARCHAR:
                return r -> {
                    StringData s = r.getString(pos);
                    return s.toString();
                };
            case BINARY:
            case VARBINARY:
                return r -> r.getBinary(pos);
            case DECIMAL: {
                int precision = org.apache.flink.table.types.logical.utils.LogicalTypeChecks.getPrecision(type);
                int scale = org.apache.flink.table.types.logical.utils.LogicalTypeChecks.getScale(type);
                return r -> {
                    DecimalData d = r.getDecimal(pos, precision, scale);
                    return d.toBigDecimal();
                };
            }
            case DATE:
                return r -> LocalDate.ofEpochDay(r.getInt(pos));
            case TIME_WITHOUT_TIME_ZONE:
                return r -> LocalTime.ofNanoOfDay(r.getInt(pos) * 1_000_000L);
            case TIMESTAMP_WITHOUT_TIME_ZONE: {
                int precision = org.apache.flink.table.types.logical.utils.LogicalTypeChecks.getPrecision(type);
                return r -> {
                    TimestampData t = r.getTimestamp(pos, precision);
                    return t.toLocalDateTime();
                };
            }
            case TIMESTAMP_WITH_LOCAL_TIME_ZONE: {
                int precision = org.apache.flink.table.types.logical.utils.LogicalTypeChecks.getPrecision(type);
                return r -> {
                    TimestampData t = r.getTimestamp(pos, precision);
                    return t.toInstant();
                };
            }
            default:
                throw new IllegalArgumentException("dbflink-sinker cannot write Flink type " + type.asSummaryString()
                        + " (supported: BOOLEAN, TINYINT..BIGINT, FLOAT, DOUBLE, DECIMAL, CHAR, VARCHAR/STRING, "
                        + "BINARY, VARBINARY/BYTES, DATE, TIME, TIMESTAMP, TIMESTAMP_LTZ)");
        }
    }
}
