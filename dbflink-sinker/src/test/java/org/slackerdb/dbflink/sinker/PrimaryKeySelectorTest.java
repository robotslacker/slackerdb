package org.slackerdb.dbflink.sinker;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class PrimaryKeySelectorTest {

    private static String key(Object... fields) {
        return new PrimaryKeySelector<Object[]>(RecordConverter.objectArray(), new int[]{0, 2}).getKey(fields);
    }

    @Test
    void sameKeyValuesGiveTheSameKey() {
        assertEquals(key(new BigDecimal("1.50"), "x", "a"), key(new BigDecimal("1.5"), "y", "a"),
                "decimal scale and non-key columns do not matter");
        assertEquals(key(new BigDecimal("0.00"), null, "a"), key(BigDecimal.ZERO, null, "a"));
        assertEquals(key(new byte[]{1, 2}, null, "a"), key(new byte[]{1, 2}, null, "a"), "arrays by content");
    }

    @Test
    void differentKeysDiffer() {
        assertNotEquals(key("a", null, "bc"), key("ab", null, "c"), "fields are delimited");
        assertNotEquals(key(null, null, "a"), key("", null, "a"), "null is not the empty string");
    }
}
