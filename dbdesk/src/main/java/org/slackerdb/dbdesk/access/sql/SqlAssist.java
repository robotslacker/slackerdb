package org.slackerdb.dbdesk.access.sql;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * SQL 控制台的补全与格式化规则（D7，纯函数；取数在 {@link SqlAssistService}）。
 *
 * <p><b>补全</b>（见 docs/DBDESK-SPIKE-RESULTS.md S1 的"客户端必须做的加工"）：</p>
 * <ul>
 *   <li>{@code 别名.} / {@code 表.} → 该表的列；{@code schema.} → 该 schema 的表（{@code sql_auto_complete} 在这两种上下文不准，
 *       由目录 {@link Catalog} 精确给出）；</li>
 *   <li>其余上下文：有 {@code autocomplete} 扩展时以 {@code sql_auto_complete} 的结果为主，按前缀过滤，目录对象排在关键字前，
 *       前缀为空时只给目录对象；没有扩展时按"光标前的关键字"从目录、函数、关键字里给出；</li>
 *   <li>本条语句用到的表的列排在最前。</li>
 * </ul>
 *
 * <p><b>格式化</b>：{@code duckdb_format_sql}；以 {@code DECLARE} / {@code BEGIN} 开头的裸 PL/SQL 块原样保留（它会被拆坏），
 * 其余语句逐条格式化。</p>
 */
public final class SqlAssist {

    /** 一次最多给出的候选数。 */
    public static final int LIMIT = 100;

    private SqlAssist() {
    }

    /** 目录：用户 schema 下的表与列，以及函数名、关键字（来自 duckdb_functions() / duckdb_keywords()）。 */
    public record Catalog(List<Table> tables, Set<String> functions, Set<String> keywords) {

        public record Table(String schema, String name, String type, List<Column> columns) {
        }

        public record Column(String name, String type) {
        }

        public static final Catalog EMPTY = new Catalog(List.of(), Set.of(), Set.of());

        Table find(String schema, String name) {
            Table loose = null;
            for (Table table : tables) {
                if (table.name().equalsIgnoreCase(name)) {
                    if (schema != null && table.schema().equalsIgnoreCase(schema)) {
                        return table;
                    }
                    if (loose == null || "main".equalsIgnoreCase(table.schema())) {
                        loose = table;
                    }
                }
            }
            return schema == null ? loose : null;
        }

        boolean isSchema(String name) {
            return tables.stream().anyMatch(t -> t.schema().equalsIgnoreCase(name));
        }
    }

    /** CodeMirror 的候选：type 用它的图标分类（namespace/type/property/function/keyword）。 */
    public record Option(String label, String type, String detail) {
    }

    /** 补全结果：替换 [from, to)（字符偏移，相对全文）；source = extension | catalog。 */
    public record Completion(int from, int to, List<Option> options, String source) {
        public static Completion none(int cursor) {
            return new Completion(cursor, cursor, List.of(), "none");
        }
    }

    /**
     * sql_auto_complete 的一行建议。它的 {@code suggestion_start} 是 UTF-8 字节偏移（S1），这里不用：
     * 替换范围由 {@link SqlContext} 按字符算出，与目录候选一致。
     */
    public record Suggestion(String text) {
    }

    /**
     * @param extension sql_auto_complete 对 {@code ctx.statementPrefix()} 的结果；扩展不可用时为 null
     */
    public static Completion complete(String text, int cursor, Catalog catalog, List<Suggestion> extension) {
        SqlContext ctx = SqlContext.at(text, cursor);
        int from = cursor - ctx.prefix().length();
        if (ctx.inLiteral()) {
            return Completion.none(cursor);
        }
        Predicate<String> matches = startsWith(ctx.prefix());
        Map<String, Option> out = new LinkedHashMap<>();

        if (ctx.qualifier() != null) {
            qualified(ctx, catalog, matches, out);
            return new Completion(from, cursor, limit(out), "catalog");
        }

        // 本条语句用到的表的列：在非"该写表名"的位置最相关
        if (!ctx.expectsTable()) {
            for (SqlContext.TableUse use : ctx.tables()) {
                Catalog.Table table = catalog.find(use.schema(), use.name());
                if (table != null) {
                    for (Catalog.Column column : table.columns()) {
                        if (matches.test(column.name())) {
                            out.putIfAbsent(key(column.name()), new Option(column.name(), "property", table.name() + " · " + column.type()));
                        }
                    }
                }
            }
        }

        if (extension != null) {
            for (Suggestion suggestion : extension) {
                String label = suggestion.text();
                if (label == null || label.isBlank() || !SqlContext.isIdentPart(label.charAt(0)) && label.charAt(0) != '"') {
                    continue; // "(" 等符号
                }
                if (!matches.test(label)) {
                    continue;
                }
                Option option = classify(label, catalog);
                if ("keyword".equals(option.type()) && ctx.prefix().isEmpty()) {
                    continue; // 前缀为空时只给目录对象
                }
                out.putIfAbsent(key(label), option);
            }
            return new Completion(from, cursor, sortCatalogFirst(out), "extension");
        }

        // 没有扩展：按上下文从目录给
        if (ctx.expectsTable()) {
            for (Catalog.Table table : catalog.tables()) {
                if (matches.test(table.name())) {
                    out.putIfAbsent(key(table.name()), new Option(table.name(), "type", table.schema()));
                }
            }
            catalog.tables().stream().map(Catalog.Table::schema).distinct().filter(matches)
                    .forEach(schema -> out.putIfAbsent(key(schema), new Option(schema, "namespace", "schema")));
        } else if (!ctx.prefix().isEmpty()) {
            for (Catalog.Table table : catalog.tables()) {
                if (matches.test(table.name())) {
                    out.putIfAbsent(key(table.name()), new Option(table.name(), "type", table.schema()));
                }
            }
            catalog.functions().stream().filter(matches).sorted()
                    .forEach(f -> out.putIfAbsent(key(f), new Option(f, "function", "function")));
        }
        if (!ctx.prefix().isEmpty()) {
            catalog.keywords().stream().filter(matches).sorted()
                    .forEach(k -> out.putIfAbsent(key(k), new Option(k.toUpperCase(Locale.ROOT), "keyword", "keyword")));
        }
        return new Completion(from, cursor, limit(out), "catalog");
    }

    private static void qualified(SqlContext ctx, Catalog catalog, Predicate<String> matches, Map<String, Option> out) {
        String qualifier = ctx.qualifier();
        String[] parts = qualifier.split("\\.");
        Catalog.Table table = null;
        SqlContext.TableUse use = parts.length == 1 ? ctx.resolve(qualifier) : null;
        if (use != null) {
            table = catalog.find(use.schema(), use.name());
        } else if (parts.length >= 2) {
            table = catalog.find(parts[parts.length - 2], parts[parts.length - 1]);
        } else if (!catalog.isSchema(qualifier)) {
            table = catalog.find(null, qualifier);
        }
        if (table != null) {
            for (Catalog.Column column : table.columns()) {
                if (matches.test(column.name())) {
                    out.putIfAbsent(key(column.name()), new Option(column.name(), "property", table.name() + " · " + column.type()));
                }
            }
            return;
        }
        if (parts.length == 1 && catalog.isSchema(qualifier)) {
            for (Catalog.Table t : catalog.tables()) {
                if (t.schema().equalsIgnoreCase(qualifier) && matches.test(t.name())) {
                    out.putIfAbsent(key(t.name()), new Option(t.name(), "type", t.schema() + " · " + t.type()));
                }
            }
        }
    }

    private static Option classify(String label, Catalog catalog) {
        String plain = label.startsWith("\"") && label.endsWith("\"") && label.length() > 1
                ? label.substring(1, label.length() - 1) : label;
        for (Catalog.Table table : catalog.tables()) {
            if (table.name().equalsIgnoreCase(plain)) {
                return new Option(label, "type", table.schema());
            }
        }
        if (catalog.isSchema(plain)) {
            return new Option(label, "namespace", "schema");
        }
        for (Catalog.Table table : catalog.tables()) {
            for (Catalog.Column column : table.columns()) {
                if (column.name().equalsIgnoreCase(plain)) {
                    return new Option(label, "property", table.name() + " · " + column.type());
                }
            }
        }
        String lower = plain.toLowerCase(Locale.ROOT);
        if (catalog.functions().contains(lower)) {
            return new Option(label, "function", "function");
        }
        if (catalog.keywords().contains(lower) || label.equals(label.toUpperCase(Locale.ROOT))) {
            return new Option(label, "keyword", "keyword");
        }
        return new Option(label, "variable", "");
    }

    private static List<Option> sortCatalogFirst(Map<String, Option> options) {
        List<Option> catalog = new ArrayList<>();
        List<Option> keywords = new ArrayList<>();
        for (Option option : options.values()) {
            ("keyword".equals(option.type()) ? keywords : catalog).add(option);
        }
        catalog.addAll(keywords);
        return catalog.size() > LIMIT ? List.copyOf(catalog.subList(0, LIMIT)) : List.copyOf(catalog);
    }

    private static List<Option> limit(Map<String, Option> options) {
        List<Option> all = new ArrayList<>(options.values());
        return all.size() > LIMIT ? List.copyOf(all.subList(0, LIMIT)) : List.copyOf(all);
    }

    private static Predicate<String> startsWith(String prefix) {
        String lower = prefix.toLowerCase(Locale.ROOT);
        return candidate -> {
            String plain = candidate.startsWith("\"") ? candidate.substring(1) : candidate;
            return plain.toLowerCase(Locale.ROOT).startsWith(lower) && !plain.equalsIgnoreCase(prefix);
        };
    }

    private static String key(String label) {
        return label.toLowerCase(Locale.ROOT);
    }

    // ------------------------------------------------------------ 格式化

    /** 格式化计划中的一段：要么交给 duckdb_format_sql，要么原样保留。 */
    public record Segment(String text, boolean format) {
    }

    /**
     * 把文本切成要格式化的段：没有裸 PL/SQL 块时整段一次格式化（保留语句之间的注释）；
     * 有时逐条处理，裸块原样保留。
     */
    public static List<Segment> formatPlan(String text) {
        List<String> statements = StatementSplitter.split(text == null ? "" : text);
        if (statements.stream().noneMatch(SqlAssist::isBarePlSql)) {
            return text == null || text.isBlank() ? List.of() : List.of(new Segment(text, true));
        }
        // 切分器会在块内的分号处切开：从 DECLARE/BEGIN 起把后续语句并进同一段，直到 BEGIN 与 END 配平
        List<Segment> segments = new ArrayList<>();
        StringBuilder block = null;
        int depth = 0;
        for (String statement : statements) {
            if (block == null && !isBarePlSql(statement)) {
                segments.add(new Segment(statement, true));
                continue;
            }
            block = block == null ? new StringBuilder(statement) : block.append(' ').append(statement);
            depth += count(statement, "(?i)\\bbegin\\b");
            if (statement.strip().matches("(?is).*\\bend\\s*;?")) {
                depth--;
            }
            if (depth <= 0) {
                segments.add(new Segment(block.toString(), false));
                block = null;
                depth = 0;
            }
        }
        if (block != null) {
            segments.add(new Segment(block.toString(), false));
        }
        return List.copyOf(segments);
    }

    private static int count(String text, String regex) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(regex).matcher(stripLeadingComments(text));
        int n = 0;
        while (m.find()) {
            n++;
        }
        return n;
    }

    /** 以 DECLARE / BEGIN 开头（跳过注释）的语句：duckdb_format_sql 会把它拆坏，不格式化。{@code DO $$ … $$} 不算。 */
    public static boolean isBarePlSql(String statement) {
        String body = stripLeadingComments(statement).toLowerCase(Locale.ROOT);
        return body.matches("(?s)^(declare|begin)\\b.*");
    }

    /** 逐段的结果拼回去：每条语句之间空一行。 */
    public static String join(List<String> parts) {
        List<String> cleaned = new ArrayList<>();
        for (String part : parts) {
            String trimmed = part.strip();
            if (!trimmed.isEmpty()) {
                cleaned.add(trimmed.endsWith(";") ? trimmed : trimmed + ";");
            }
        }
        return String.join("\n\n", cleaned);
    }

    private static String stripLeadingComments(String text) {
        String s = text.stripLeading();
        while (true) {
            if (s.startsWith("--")) {
                int nl = s.indexOf('\n');
                s = nl < 0 ? "" : s.substring(nl + 1).stripLeading();
            } else if (s.startsWith("/*")) {
                int end = s.indexOf("*/");
                s = end < 0 ? "" : s.substring(end + 2).stripLeading();
            } else {
                return s;
            }
        }
    }
}
