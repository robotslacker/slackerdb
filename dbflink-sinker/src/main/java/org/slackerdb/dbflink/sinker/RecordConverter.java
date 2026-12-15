package org.slackerdb.dbflink.sinker;

import org.apache.flink.types.Row;

import java.io.Serializable;

/**
 * Turns a stream record into the column values of one target row, in the order of the sink's
 * columns. Values are plain Java objects: {@code Boolean}, integer boxes, {@code BigInteger},
 * {@code Float}/{@code Double}, {@code BigDecimal}, {@code String}, {@code byte[]}, {@code UUID},
 * {@code LocalDate}, {@code LocalTime}, {@code LocalDateTime} (TIMESTAMP),
 * {@code Instant}/{@code OffsetDateTime} (TIMESTAMPTZ), or {@code null}.
 */
@FunctionalInterface
public interface RecordConverter<T> extends Serializable {

    Object[] toFields(T record);

    /** Positional fields of a {@link Row}. */
    static RecordConverter<Row> row() {
        return r -> {
            Object[] fields = new Object[r.getArity()];
            for (int i = 0; i < fields.length; i++) {
                fields[i] = r.getField(i);
            }
            return fields;
        };
    }

    /** The record already is the field array. */
    static RecordConverter<Object[]> objectArray() {
        return r -> r;
    }
}
