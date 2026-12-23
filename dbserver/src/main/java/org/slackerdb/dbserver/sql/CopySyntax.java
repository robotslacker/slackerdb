package org.slackerdb.dbserver.sql;

import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * {@code COPY ... FROM STDIN / TO STDOUT} 的识别与旧式选项的规整。
 *
 * <p>PG 至今接受 7.3 以来的旧写法（{@code WITH DELIMITER AS '|' NULL AS '' CSV HEADER}），
 * psycopg2 的 {@code copy_from / copy_to} 发的就是它。这里把它改写成带括号的新写法，
 * 后面的语法解析只需要认一种。</p>
 *
 * <p>更重要的是{@link #rejectServerStdio 兜底}：DuckDB 把 {@code STDIN / STDOUT} 理解成
 * <b>服务器进程自己</b>的标准输入输出。语句一旦漏给它，数据会写进服务器的控制台
 * （重定向到文件时还会先清空那个文件），客户端却只看到"成功、零行"。</p>
 */
public final class CopySyntax {

    private CopySyntax() {
    }

    /** 不是 COPY，或数据源/目标不是 STDIN/STDOUT 时返回 false。只看结构，不管选项写得对不对。 */
    public static boolean isClientStream(String sql) {
        return streamKeywordEnd(sql) >= 0;
    }

    /** 方向：true = FROM（导入）。只对 {@link #isClientStream} 为 true 的语句有意义。 */
    public static boolean isImport(String sql) {
        Scanner scanner = new Scanner(sql);
        return seekStream(scanner) && scanner.direction.equals("FROM");
    }

    /** 阻止 COPY STDIN/STDOUT 落到 DuckDB 手里（多语句脚本、匿名块、管理口执行的 SQL 都会走到这里）。 */
    public static void rejectServerStdio(String sql) throws SQLException {
        if (isClientStream(sql)) {
            throw new SQLException("COPY FROM STDIN / TO STDOUT must be sent as a single statement "
                    + "over the PostgreSQL protocol", "0A000");
        }
    }

    /**
     * 把 STDIN/STDOUT 之后的选项统一成 {@code (KEY 'value', ...)}；不是客户端流式 COPY 时原样返回。
     *
     * @throws IllegalArgumentException 选项部分有语法错误或不支持的写法（消息可直接回给客户端）
     */
    public static String normalize(String sql) {
        Scanner scanner = new Scanner(sql);
        if (!seekStream(scanner)) {
            return sql;
        }
        int end = scanner.end;
        Map<String, String> options = new LinkedHashMap<>();
        boolean more = scanner.next();
        if (more && scanner.isWord("WITH")) {
            more = scanner.next();
        }
        if (more && scanner.isPunctuation('(')) {
            parenthesized(scanner, options);
            more = scanner.next();
        } else {
            while (more && !scanner.isPunctuation(';')) {
                more = legacyOption(scanner, options);
            }
        }
        if (more && scanner.isPunctuation(';')) {
            more = scanner.next();
        }
        if (more) {
            throw syntaxError(scanner);
        }
        if (options.isEmpty()) {
            return sql.substring(0, end);
        }
        StringBuilder out = new StringBuilder(sql.substring(0, end)).append(" (");
        String separator = "";
        for (Map.Entry<String, String> option : options.entrySet()) {
            out.append(separator).append(option.getKey()).append(" '")
                    .append(option.getValue().replace("'", "''")).append('\'');
            separator = ", ";
        }
        return out.append(')').toString();
    }

    /** {@code (FORMAT csv, HEADER, DELIMITER E'\t')}；进入时停在左括号，返回时停在右括号。 */
    private static void parenthesized(Scanner scanner, Map<String, String> options) {
        require(scanner);
        while (true) {
            if (scanner.kind != Kind.WORD) {
                throw syntaxError(scanner);
            }
            String key = scanner.text.toUpperCase(Locale.ROOT);
            require(scanner);
            if (scanner.isPunctuation('=')) {
                require(scanner);
            }
            String value = "TRUE";
            if (scanner.kind != Kind.PUNCTUATION) {
                value = scanner.text;
                require(scanner);
            }
            put(options, key, value);
            if (scanner.isPunctuation(')')) {
                return;
            }
            if (!scanner.isPunctuation(',')) {
                throw syntaxError(scanner);
            }
            require(scanner);
        }
    }

    /** 读一个旧式选项，返回后面是否还有记号。 */
    private static boolean legacyOption(Scanner scanner, Map<String, String> options) {
        if (scanner.kind != Kind.WORD) {
            throw syntaxError(scanner);
        }
        String key = scanner.text.toUpperCase(Locale.ROOT);
        switch (key) {
            case "CSV", "BINARY" -> {
                put(options, "FORMAT", key);
                return scanner.next();
            }
            case "HEADER", "FREEZE" -> {
                put(options, key, "TRUE");
                return scanner.next();
            }
            case "USING" -> {
                // 最老的写法：[USING] DELIMITERS '|'
                require(scanner);
                if (!scanner.isWord("DELIMITERS")) {
                    throw syntaxError(scanner);
                }
                key = "DELIMITER";
            }
            case "DELIMITERS" -> key = "DELIMITER";
            case "DELIMITER", "NULL", "QUOTE", "ESCAPE", "ENCODING" -> {
            }
            case "FORCE" -> throw new IllegalArgumentException("COPY FORCE options are not supported");
            default -> throw syntaxError(scanner);
        }
        require(scanner);
        if (scanner.isWord("AS")) {
            require(scanner);
        }
        if (scanner.kind != Kind.STRING) {
            throw syntaxError(scanner);
        }
        put(options, key, scanner.text);
        return scanner.next();
    }

    private static void put(Map<String, String> options, String key, String value) {
        if (options.putIfAbsent(key, value) != null) {
            throw new IllegalArgumentException("conflicting or redundant COPY options: " + key);
        }
    }

    private static void require(Scanner scanner) {
        if (!scanner.next()) {
            throw new IllegalArgumentException("syntax error at end of COPY statement");
        }
    }

    private static IllegalArgumentException syntaxError(Scanner scanner) {
        return new IllegalArgumentException("syntax error at or near \"" + scanner.text + "\" in COPY options");
    }

    private static int streamKeywordEnd(String sql) {
        if (sql == null) {
            return -1;
        }
        Scanner scanner = new Scanner(sql);
        return seekStream(scanner) ? scanner.end : -1;
    }

    /** 找到括号之外的 {@code FROM|TO STDIN|STDOUT}，停在 STDIN/STDOUT 上。非 COPY 语句看一个词就返回。 */
    private static boolean seekStream(Scanner scanner) {
        if (!scanner.next() || !scanner.isWord("COPY")) {
            return false;
        }
        int depth = 0;
        boolean more = scanner.next();
        while (more) {
            if (scanner.isPunctuation('(')) {
                depth++;
            } else if (scanner.isPunctuation(')')) {
                depth--;
            } else if (scanner.isPunctuation(';') && depth == 0) {
                return false;
            } else if (depth == 0 && (scanner.isWord("FROM") || scanner.isWord("TO"))) {
                scanner.direction = scanner.text.toUpperCase(Locale.ROOT);
                return scanner.next() && (scanner.isWord("STDIN") || scanner.isWord("STDOUT"));
            }
            more = scanner.next();
        }
        return false;
    }

    private enum Kind { WORD, STRING, QUOTED_IDENTIFIER, PUNCTUATION }

    /** 只区分 COPY 语句外壳需要的几类记号；空白、注释、报文结尾的 0 字节跳过。 */
    private static final class Scanner {
        private final String sql;
        private int position;
        private Kind kind;
        /** 记号内容；字符串已去引号并还原转义。 */
        private String text = "";
        private int end;
        private String direction = "";

        private Scanner(String sql) {
            this.sql = sql;
        }

        private boolean isWord(String word) {
            return kind == Kind.WORD && text.equalsIgnoreCase(word);
        }

        private boolean isPunctuation(char c) {
            return kind == Kind.PUNCTUATION && text.charAt(0) == c;
        }

        private boolean next() {
            skipBlank();
            int start = position;
            if (start >= sql.length()) {
                return false;
            }
            char c = sql.charAt(start);
            if (c == '\'' || c == '"') {
                quoted(c, false);
                kind = c == '"' ? Kind.QUOTED_IDENTIFIER : Kind.STRING;
            } else if ((c == 'E' || c == 'e') && start + 1 < sql.length() && sql.charAt(start + 1) == '\'') {
                position++;
                quoted('\'', true);
                kind = Kind.STRING;
            } else if (Character.isLetterOrDigit(c) || c == '_') {
                while (position < sql.length() && (Character.isLetterOrDigit(sql.charAt(position))
                        || "_$.".indexOf(sql.charAt(position)) >= 0)) {
                    position++;
                }
                kind = Kind.WORD;
                text = sql.substring(start, position);
            } else {
                position++;
                kind = Kind.PUNCTUATION;
                text = String.valueOf(c);
            }
            end = position;
            return true;
        }

        private void skipBlank() {
            while (position < sql.length()) {
                char c = sql.charAt(position);
                if (Character.isWhitespace(c) || c == 0) {
                    position++;
                } else if (sql.startsWith("--", position)) {
                    int newline = sql.indexOf('\n', position);
                    position = newline < 0 ? sql.length() : newline + 1;
                } else if (sql.startsWith("/*", position)) {
                    int close = sql.indexOf("*/", position + 2);
                    position = close < 0 ? sql.length() : close + 2;
                } else {
                    return;
                }
            }
        }

        private void quoted(char quote, boolean escapes) {
            StringBuilder value = new StringBuilder();
            position++;
            while (position < sql.length()) {
                char c = sql.charAt(position++);
                if (c == quote) {
                    if (position < sql.length() && sql.charAt(position) == quote) {
                        position++;
                    } else {
                        break;
                    }
                } else if (escapes && c == '\\' && position < sql.length()) {
                    char escaped = sql.charAt(position++);
                    c = switch (escaped) {
                        case 't' -> '\t';
                        case 'n' -> '\n';
                        case 'r' -> '\r';
                        case 'b' -> '\b';
                        case 'f' -> '\f';
                        default -> escaped;
                    };
                }
                value.append(c);
            }
            text = value.toString();
        }
    }
}
