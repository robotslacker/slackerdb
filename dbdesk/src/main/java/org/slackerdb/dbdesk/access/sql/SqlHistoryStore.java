package org.slackerdb.dbdesk.access.sql;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 本地 SQL 历史（JSONL，一行一条）。默认 {@code ~/.dbdesk/sql-history.jsonl}，保留最近 200 条。
 *
 * <p><b>为什么是一行一条</b>：追加便宜（不要每次读整份再重写），坏一行也只丢那一行；
 * 超过上限时整体重写一次，把最旧的裁掉。</p>
 *
 * <p><b>连续重复不记</b>：反复点执行同一条（比如调参数）会把历史刷满，没有价值。</p>
 */
public final class SqlHistoryStore {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int DEFAULT_MAX_ENTRIES = 200;

    /** 一条历史：语句 + 时间（ISO-8601）。 */
    public record Entry(String sql, String at) {
        public String preview() {
            String firstLine = sql.lines().findFirst().orElse(sql).strip();
            return firstLine.length() <= 80 ? firstLine : firstLine.substring(0, 80) + "…";
        }
    }

    private final Path file;
    private final int maxEntries;

    public SqlHistoryStore(Path file, int maxEntries) {
        this.file = file;
        this.maxEntries = Math.max(1, maxEntries);
    }

    public static SqlHistoryStore defaultStore() {
        String override = System.getProperty("dbdesk.history.file");
        Path path = override != null && !override.isBlank()
                ? Path.of(override)
                : Path.of(System.getProperty("user.home"), ".dbdesk", "sql-history.jsonl");
        return new SqlHistoryStore(path, DEFAULT_MAX_ENTRIES);
    }

    public Path file() {
        return file;
    }

    /** 追加一条（连续重复忽略）。 */
    public synchronized void append(String sql, Instant at) {
        String statement = sql == null ? "" : sql.strip();
        if (statement.isEmpty()) {
            return;
        }
        List<Entry> entries = readAll();
        if (!entries.isEmpty() && entries.get(entries.size() - 1).sql().equals(statement)) {
            return;
        }
        entries.add(new Entry(statement, at.toString()));
        if (entries.size() > maxEntries) {
            entries = new ArrayList<>(entries.subList(entries.size() - maxEntries, entries.size()));
        }
        writeAll(entries);
    }

    /** 最近的条目，**新的在前**。 */
    public synchronized List<Entry> recent(int limit) {
        List<Entry> all = readAll();
        List<Entry> reversed = new ArrayList<>(all.size());
        for (int i = all.size() - 1; i >= 0; i--) {
            reversed.add(all.get(i));
        }
        return reversed.size() <= limit ? List.copyOf(reversed) : List.copyOf(reversed.subList(0, limit));
    }

    private List<Entry> readAll() {
        if (!Files.isRegularFile(file)) {
            return new ArrayList<>();
        }
        List<Entry> entries = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    JsonNode node = JSON.readTree(line);
                    String sql = node.path("sql").asText("");
                    if (!sql.isBlank()) {
                        entries.add(new Entry(sql, node.path("at").asText("")));
                    }
                } catch (RuntimeException ignored) {
                    // 坏行跳过，不影响其它历史
                }
            }
        } catch (IOException e) {
            return new ArrayList<>();
        }
        return entries;
    }

    private void writeAll(List<Entry> entries) {
        StringBuilder builder = new StringBuilder(entries.size() * 64);
        for (Entry entry : entries) {
            ObjectNode node = JSON.createObjectNode();
            node.put("sql", entry.sql());
            node.put("at", entry.at());
            builder.append(JSON.writeValueAsString(node)).append('\n');
        }
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(temp, builder.toString(), StandardCharsets.UTF_8);
            Files.move(temp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            // 历史写不进去不该打断执行：静默失败
        }
    }
}
