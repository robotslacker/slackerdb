package org.slackerdb.dbsyncer.model;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpillableEventListTest {

    private static ChangeEvent event(int id) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("name", "row-" + id);
        return ChangeEvent.insert("db", "t", row, id);
    }

    @Test
    void smallTransactionsStayInMemory() {
        try (SpillableEventList list = new SpillableEventList(1 << 20)) {
            for (int i = 0; i < 10; i++) {
                list.add(event(i));
            }
            assertFalse(list.spilled());
            assertEquals(10, list.size());
            assertEquals(7, list.get(7).after().get("id"));
        }
    }

    @Test
    void largeTransactionsSpillAndReadBackInOrderRepeatedly() {
        try (SpillableEventList list = new SpillableEventList(10_000)) {
            for (int i = 0; i < 5_000; i++) {
                list.add(event(i));
            }
            assertTrue(list.spilled());
            assertEquals(5_000, list.size());
            // 写入端：按块复制；重试时从头再读一遍。
            for (int attempt = 0; attempt < 2; attempt++) {
                int expected = 0;
                for (int offset = 0; offset < list.size(); offset += 2_000) {
                    List<ChangeEvent> chunk = new ArrayList<>(list.subList(offset, Math.min(list.size(), offset + 2_000)));
                    for (ChangeEvent e : chunk) {
                        assertEquals(expected++, e.after().get("id"));
                    }
                }
                assertEquals(5_000, expected);
            }
            assertEquals(4_999, list.get(4_999).after().get("id"));
            assertEquals(3, list.get(3).after().get("id"), "reading backwards reopens the file");
            list.clear();
            assertFalse(list.spilled());
            assertEquals(0, list.size());
        }
    }

    /** 溢出要能序列化解码器产出的所有值类型。 */
    @Test
    void everyCanonicalValueTypeSurvivesTheSpill() {
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("d", LocalDate.of(1000, 1, 1));
        before.put("dt", LocalDateTime.parse("2024-06-01T12:34:56.123456"));
        before.put("ts", OffsetDateTime.parse("2024-06-01T04:34:56.123456Z"));
        before.put("dec", new BigDecimal("-12345678901234567890.0000000001"));
        before.put("u64", new java.math.BigInteger("18446744073709551615"));
        before.put("blob", new byte[]{0, 1, (byte) 0xff});
        before.put("flag", Boolean.TRUE);
        before.put("f", 1.5f);
        before.put("nothing", null);
        Map<String, Object> after = new LinkedHashMap<>(before);
        after.put("flag", Boolean.FALSE);
        try (SpillableEventList list = new SpillableEventList(1)) {
            list.add(ChangeEvent.update("db", "t", before, after, Set.of("x"), 42));
            list.add(event(2));
            assertTrue(list.spilled());
            ChangeEvent read = list.get(0);
            assertEquals(ChangeEvent.Op.UPDATE, read.op());
            assertEquals(42, read.timestamp());
            assertEquals(Set.of("x"), read.missingColumns());
            for (String key : List.of("d", "dt", "ts", "dec", "u64", "flag", "f")) {
                assertEquals(before.get(key), read.before().get(key), key);
            }
            assertArrayEquals((byte[]) before.get("blob"), (byte[]) read.before().get("blob"));
            assertTrue(read.before().containsKey("nothing"));
            assertNull(read.before().get("nothing"));
            assertEquals(Boolean.FALSE, read.after().get("flag"));
        }
    }
}
