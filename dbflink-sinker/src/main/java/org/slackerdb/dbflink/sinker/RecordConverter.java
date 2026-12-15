package org.slackerdb.dbflink.sinker;

import org.apache.flink.types.Row;
import org.apache.flink.types.RowKind;

import java.io.Serializable;

/**
 * Turns a stream record into the column values of one target row, in the order of the sink's
 * columns. Values are plain Java objects: {@code Boolean}, integer boxes, {@code BigInteger},
 * {@code Float}/{@code Double}, {@code BigDecimal}, {@code String}, {@code byte[]}, {@code UUID},
 * {@code LocalDate}, {@code LocalTime}, {@code LocalDateTime} (TIMESTAMP),
 * {@code Instant}/{@code OffsetDateTime} (TIMESTAMPTZ), or {@code null}.
 *
 * <p>With a primary key (upsert), {@link #kind} tells inserts and updates (both written as the
 * new row) from deletes; {@code UPDATE_BEFORE} is ignored. Without a primary key every record
 * must be an {@code INSERT}.</p>
 */
@FunctionalInterface
public interface RecordConverter<T> extends Serializable {

    Object[] toFields(T record);

    /** Change kind of the record; default {@code INSERT}. */
    default RowKind kind(T record) {
        return RowKind.INSERT;
    }

    /** Positional fields of a {@link Row}; the change kind is {@link Row#getKind()}. */
    static RecordConverter<Row> row() {
        return new RowRecordConverter();
    }

    /** The record already is the field array; every record is an insert. */
    static RecordConverter<Object[]> objectArray() {
        return r -> r;
    }
}

final class RowRecordConverter implements RecordConverter<Row> {
    private static final long serialVersionUID = 1L;

    @Override
    public Object[] toFields(Row r) {
        Object[] fields = new Object[r.getArity()];
        for (int i = 0; i < fields.length; i++) {
            fields[i] = r.getField(i);
        }
        return fields;
    }

    @Override
    public RowKind kind(Row r) {
        return r.getKind();
    }
}
