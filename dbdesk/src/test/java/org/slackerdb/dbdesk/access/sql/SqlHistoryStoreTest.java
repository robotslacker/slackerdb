package org.slackerdb.dbdesk.access.sql;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link SqlHistoryStore} 的用例：顺序、去重、上限裁剪、坏行容忍。 */
class SqlHistoryStoreTest {

    @TempDir
    Path tempDir;

    private SqlHistoryStore store(int max) {
        return new SqlHistoryStore(tempDir.resolve("sql-history.jsonl"), max);
    }

    @Test
    void newestFirstAndDedupeConsecutive() {
        SqlHistoryStore store = store(50);
        store.append("select 1", Instant.parse("2026-10-22T00:00:00Z"));
        store.append("select 2", Instant.parse("2026-10-22T00:00:01Z"));
        store.append("select 2", Instant.parse("2026-10-22T00:00:02Z"));

        List<SqlHistoryStore.Entry> recent = store.recent(10);

        assertEquals(2, recent.size(), "连续重复不应重复记");
        assertEquals("select 2", recent.get(0).sql());
        assertEquals("select 1", recent.get(1).sql());
    }

    @Test
    void trimsToMaxEntries() {
        SqlHistoryStore store = store(3);
        for (int i = 0; i < 6; i++) {
            store.append("select " + i, Instant.parse("2026-10-22T00:00:0" + i + "Z"));
        }

        List<SqlHistoryStore.Entry> recent = store.recent(10);

        assertEquals(3, recent.size());
        assertEquals("select 5", recent.get(0).sql());
        assertEquals("select 3", recent.get(2).sql());
    }

    @Test
    void ignoresBlankStatements() {
        SqlHistoryStore store = store(10);
        store.append("   ", Instant.now());
        store.append(null, Instant.now());

        assertTrue(store.recent(10).isEmpty());
    }

    @Test
    void skipsCorruptLines() throws Exception {
        Path file = tempDir.resolve("sql-history.jsonl");
        Files.writeString(file, """
                {"sql":"select 1","at":"2026-10-22T00:00:00Z"}
                this is not json
                {"sql":"select 2","at":"2026-10-22T00:00:01Z"}
                """, StandardCharsets.UTF_8);

        List<SqlHistoryStore.Entry> recent = new SqlHistoryStore(file, 10).recent(10);

        assertEquals(2, recent.size());
        assertEquals("select 2", recent.get(0).sql());
    }

    @Test
    void entryPreviewIsSingleLineAndShort() {
        SqlHistoryStore.Entry entry = new SqlHistoryStore.Entry(
                "select *\nfrom m0_probe\n" + "x".repeat(200), "2026-10-22T00:00:00Z");

        assertTrue(entry.preview().length() <= 81);
        assertTrue(entry.preview().startsWith("select *"));
    }
}
