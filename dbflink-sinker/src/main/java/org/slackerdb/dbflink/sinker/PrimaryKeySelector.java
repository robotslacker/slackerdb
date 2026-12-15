package org.slackerdb.dbflink.sinker;

import org.apache.flink.api.java.functions.KeySelector;

import java.math.BigDecimal;
import java.util.Base64;

/**
 * Keys a record by its primary key values, so that all changes of one key reach one writer
 * subtask in order. The key is a canonical string: it must hash the same in every task.
 */
final class PrimaryKeySelector<IN> implements KeySelector<IN, String> {
    private static final long serialVersionUID = 1L;

    private final RecordConverter<IN> converter;
    private final int[] positions;

    PrimaryKeySelector(RecordConverter<IN> converter, int[] positions) {
        this.converter = converter;
        this.positions = positions.clone();
    }

    @Override
    public String getKey(IN record) {
        return key(converter.toFields(record), positions);
    }

    /** Canonical string of the key fields at {@code positions}. */
    static String key(Object[] fields, int[] positions) {
        StringBuilder key = new StringBuilder();
        for (int p : positions) {
            Object v = p < fields.length ? fields[p] : null;
            key.append('\u0001');
            if (v == null) {
                key.append('\u0000');
            } else if (v instanceof byte[] b) {
                key.append(Base64.getEncoder().encodeToString(b));
            } else if (v instanceof BigDecimal d) {
                key.append(d.signum() == 0 ? "0" : d.stripTrailingZeros().toPlainString());
            } else {
                key.append(v);
            }
        }
        return key.toString();
    }
}
