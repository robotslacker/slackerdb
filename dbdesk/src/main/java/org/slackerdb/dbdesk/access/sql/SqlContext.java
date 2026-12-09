package org.slackerdb.dbdesk.access.sql;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 补全用的光标上下文（D7，纯函数）：当前语句、正在输入的前缀、前缀前的限定名（{@code x.}）、
 * 本条语句 FROM / JOIN 引用的表与别名、光标前最近的关键字。
 *
 * <p>只做补全需要的最小词法：字符串、引号标识符、注释被跳过；子查询里的表也会被收集（够用即可）。</p>
 */
public record SqlContext(
        /** 当前语句在全文里的起点（字符下标） */
        int statementStart,
        /** 当前语句从起点到光标的文本（交给 sql_auto_complete） */
        String statementPrefix,
        /** 光标前正在输入的标识符（可能为空） */
        String prefix,
        /** 前缀前的限定名（{@code o.am} 里的 {@code o}；{@code sales.orders.} 里的 {@code sales.orders}）；没有为 null */
        String qualifier,
        /** 本条语句引用的表（按出现顺序） */
        List<TableUse> tables,
        /** 光标前最近的关键字（小写），没有为空串 */
        String previousKeyword,
        /** 光标在字符串或注释里（此时不补全） */
        boolean inLiteral) {

    /** 语句里引用的一张表：{@code schema} 可空；{@code alias} 可空。 */
    public record TableUse(String schema, String name, String alias) {
    }

    /** 这些词出现在表名后时不是别名。 */
    private static final Set<String> NOT_ALIAS = Set.of(
            "where", "join", "inner", "left", "right", "full", "outer", "cross", "natural", "on", "using",
            "group", "order", "limit", "offset", "having", "qualify", "window", "union", "except", "intersect",
            "set", "values", "select", "from", "as", "positional", "asof", "anti", "semi", "lateral", "returning",
            "pivot", "unpivot", "sample", "tablesample", "and", "or", "into");

    /** FROM 之后、遇到这些词就结束表列表。 */
    private static final Set<String> FROM_END = Set.of(
            "where", "group", "order", "limit", "offset", "having", "qualify", "window", "union", "except",
            "intersect", "on", "using", "set", "returning", "select");

    public static SqlContext at(String text, int cursor) {
        String sql = text == null ? "" : text;
        int pos = Math.max(0, Math.min(cursor, sql.length()));
        List<Token> tokens = tokenize(sql);
        boolean inLiteral = tokens.stream().anyMatch(t -> t.opaque() && t.start() < pos && pos < t.end()
                || t.opaque() && t.unterminated() && t.start() < pos);

        // 当前语句：光标所在的顶层分号区间
        int start = 0;
        int end = sql.length();
        for (Token t : tokens) {
            if (t.kind() == Kind.SEMI) {
                if (t.end() <= pos) {
                    start = t.end();
                } else {
                    end = t.start();
                    break;
                }
            }
        }
        final int stmtStart = start;
        final int stmtEnd = end;
        List<Token> stmt = tokens.stream().filter(t -> t.start() >= stmtStart && t.end() <= stmtEnd).toList();

        // 前缀与限定名
        int p = pos;
        while (p > stmtStart && isIdentPart(sql.charAt(p - 1))) {
            p--;
        }
        String prefix = sql.substring(p, pos);
        String qualifier = null;
        int qualifierStart = p;
        if (p > stmtStart && sql.charAt(p - 1) == '.') {
            List<String> parts = new ArrayList<>();
            int q = p - 1;
            while (q > stmtStart && sql.charAt(q) == '.') {
                int e = q;
                int s = q;
                if (s > stmtStart && sql.charAt(s - 1) == '"') {
                    int open = sql.lastIndexOf('"', s - 2);
                    if (open < stmtStart) {
                        break;
                    }
                    parts.addFirst(sql.substring(open + 1, s - 1));
                    q = open - 1;
                    qualifierStart = open;
                } else {
                    while (s > stmtStart && isIdentPart(sql.charAt(s - 1))) {
                        s--;
                    }
                    if (s == e) {
                        break;
                    }
                    parts.addFirst(sql.substring(s, e));
                    q = s - 1;
                    qualifierStart = s;
                }
                if (q < stmtStart || sql.charAt(q) != '.') {
                    break;
                }
            }
            qualifier = parts.isEmpty() ? null : String.join(".", parts);
        }

        String previousKeyword = "";
        for (int i = stmt.size() - 1; i >= 0; i--) {
            Token t = stmt.get(i);
            if (t.end() <= qualifierStart && t.kind() == Kind.WORD) {
                previousKeyword = t.text().toLowerCase(Locale.ROOT);
                break;
            }
            if (t.end() <= qualifierStart && t.kind() != Kind.WORD) {
                previousKeyword = t.text();
                break;
            }
        }

        return new SqlContext(stmtStart, sql.substring(stmtStart, pos), prefix, qualifier,
                tablesOf(stmt), previousKeyword, inLiteral);
    }

    /** 光标在 FROM / JOIN / INTO / UPDATE / TABLE 之后：该补表名。 */
    public boolean expectsTable() {
        return Set.of("from", "join", "into", "update", "table", "describe").contains(previousKeyword)
                || ",".equals(previousKeyword) && commaInFromList();
    }

    private boolean commaInFromList() {
        // 粗略：语句前缀里最后一个 FROM 之后没有 WHERE/GROUP… 时，逗号属于表列表
        String lower = statementPrefix.toLowerCase(Locale.ROOT);
        int from = lower.lastIndexOf("from");
        if (from < 0) {
            return false;
        }
        String tail = lower.substring(from);
        return FROM_END.stream().noneMatch(word -> tail.matches("(?s).*\\b" + word + "\\b.*"));
    }

    /** 按别名或表名找表：别名优先（大小写不敏感）。 */
    public TableUse resolve(String name) {
        for (TableUse use : tables) {
            if (use.alias() != null && use.alias().equalsIgnoreCase(name)) {
                return use;
            }
        }
        for (TableUse use : tables) {
            if (use.alias() == null && use.name().equalsIgnoreCase(name)
                    || (use.schema() != null && (use.schema() + "." + use.name()).equalsIgnoreCase(name))) {
                return use;
            }
        }
        return null;
    }

    // ------------------------------------------------------------ 词法

    private enum Kind { WORD, QUOTED, DOT, COMMA, SEMI, LPAREN, RPAREN, OTHER, STRING, COMMENT }

    private record Token(Kind kind, String text, int start, int end, boolean unterminated) {
        boolean opaque() {
            return kind == Kind.STRING || kind == Kind.COMMENT;
        }
    }

    static boolean isIdentPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    private static List<Token> tokenize(String s) {
        List<Token> tokens = new ArrayList<>();
        int i = 0;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if (c == '-' && i + 1 < n && s.charAt(i + 1) == '-') {
                int e = s.indexOf('\n', i);
                e = e < 0 ? n : e;
                tokens.add(new Token(Kind.COMMENT, "", i, e, false));
                i = e;
            } else if (c == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
                int e = s.indexOf("*/", i + 2);
                tokens.add(new Token(Kind.COMMENT, "", i, e < 0 ? n : e + 2, e < 0));
                i = e < 0 ? n : e + 2;
            } else if (c == '\'') {
                int e = i + 1;
                while (e < n && (s.charAt(e) != '\'' || (e + 1 < n && s.charAt(e + 1) == '\'' && ++e > 0))) {
                    e++;
                }
                tokens.add(new Token(Kind.STRING, "", i, Math.min(e + 1, n), e >= n));
                i = Math.min(e + 1, n);
            } else if (c == '$' && i + 1 < n && s.charAt(i + 1) == '$') {
                int e = s.indexOf("$$", i + 2);
                tokens.add(new Token(Kind.STRING, "", i, e < 0 ? n : e + 2, e < 0));
                i = e < 0 ? n : e + 2;
            } else if (c == '"') {
                int e = s.indexOf('"', i + 1);
                int stop = e < 0 ? n : e + 1;
                tokens.add(new Token(Kind.QUOTED, s.substring(i + 1, e < 0 ? n : e), i, stop, e < 0));
                i = stop;
            } else if (isIdentPart(c)) {
                int e = i;
                while (e < n && isIdentPart(s.charAt(e))) {
                    e++;
                }
                tokens.add(new Token(Kind.WORD, s.substring(i, e), i, e, false));
                i = e;
            } else {
                Kind kind = switch (c) {
                    case '.' -> Kind.DOT;
                    case ',' -> Kind.COMMA;
                    case ';' -> Kind.SEMI;
                    case '(' -> Kind.LPAREN;
                    case ')' -> Kind.RPAREN;
                    default -> Kind.OTHER;
                };
                tokens.add(new Token(kind, String.valueOf(c), i, i + 1, false));
                i++;
            }
        }
        return tokens;
    }

    private static boolean isName(Token t) {
        return t.kind() == Kind.WORD || t.kind() == Kind.QUOTED;
    }

    /** FROM a [as] x, b y JOIN c z … 里的表与别名。 */
    private static List<TableUse> tablesOf(List<Token> all) {
        List<Token> tokens = all.stream().filter(t -> t.kind() != Kind.COMMENT).toList();
        Map<String, TableUse> found = new LinkedHashMap<>();
        for (int i = 0; i < tokens.size(); i++) {
            String word = tokens.get(i).kind() == Kind.WORD ? tokens.get(i).text().toLowerCase(Locale.ROOT) : "";
            if (!word.equals("from") && !word.equals("join") && !word.equals("update") && !word.equals("into")) {
                continue;
            }
            int j = i + 1;
            while (true) {
                if (j >= tokens.size() || !isName(tokens.get(j))) {
                    break;
                }
                List<String> parts = new ArrayList<>();
                parts.add(tokens.get(j).text());
                j++;
                while (j + 1 < tokens.size() && tokens.get(j).kind() == Kind.DOT && isName(tokens.get(j + 1))) {
                    parts.add(tokens.get(j + 1).text());
                    j += 2;
                }
                if (j < tokens.size() && tokens.get(j).kind() == Kind.LPAREN) {
                    break; // 表函数 read_csv(...) 等，不是表
                }
                String alias = null;
                if (j < tokens.size() && tokens.get(j).kind() == Kind.WORD
                        && tokens.get(j).text().equalsIgnoreCase("as") && j + 1 < tokens.size() && isName(tokens.get(j + 1))) {
                    alias = tokens.get(j + 1).text();
                    j += 2;
                } else if (j < tokens.size() && isName(tokens.get(j))
                        && !NOT_ALIAS.contains(tokens.get(j).text().toLowerCase(Locale.ROOT))) {
                    alias = tokens.get(j).text();
                    j++;
                }
                String name = parts.getLast();
                String schema = parts.size() >= 2 ? parts.get(parts.size() - 2) : null;
                found.putIfAbsent((schema + "." + name + "/" + alias).toLowerCase(Locale.ROOT), new TableUse(schema, name, alias));
                if (word.equals("from") && j < tokens.size() && tokens.get(j).kind() == Kind.COMMA) {
                    j++;
                    continue;
                }
                break;
            }
        }
        return List.copyOf(found.values());
    }
}
