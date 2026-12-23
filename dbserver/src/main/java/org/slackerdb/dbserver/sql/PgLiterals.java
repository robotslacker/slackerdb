package org.slackerdb.dbserver.sql;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PG 与 DuckDB 写法不同的两种文本值：数组 {@code {1,2}} 与 bytea {@code \x00ff}。
 *
 * <p>它们有两个入口，规则必须一致，因此放在一起：</p>
 * <ul>
 *   <li>SQL 里带类型转换的字面量（{@link #rewrite}）：{@code '{1,2}'::integer[]}、{@code E'\\x00ff'::bytea}。
 *       {@code postgres_fdw} 把 {@code IN (1,2)} 下推成 {@code = ANY ('{1,2}'::integer[])}；</li>
 *   <li>扩展协议的文本参数（{@link #arrayParameterToDuckDb}、{@link #parseByteaHex}）。</li>
 * </ul>
 *
 * <p>DuckDB 的列表文本以 {@code [} 开头，{@code {…}} 形式一律转换失败，所以改写数组不会影响原本能执行的语句。
 * bytea 则不同：DuckDB 把 {@code \x00ff} 读成一个字节 0x00 加两个字符 {@code ff}，不报错但数据是坏的。</p>
 */
public final class PgLiterals {

    /** 数组元素类型 + 一个或多个 {@code []}；组 1 = 元素类型，组 2 = 维度。 */
    private static final String ARRAY_TYPE =
            "(?:pg_catalog\\s*\\.\\s*)?([A-Za-z_]\\w*(?:\\s+(?:precision|varying))?(?:\\s*\\([\\d\\s,]*\\))?"
                    + "(?:\\s+with(?:out)?\\s+time\\s+zone)?)((?:\\s*\\[\\s*\\d*\\s*])+)";
    private static final Pattern ARRAY_CAST =
            Pattern.compile("\\s*::\\s*" + ARRAY_TYPE, Pattern.CASE_INSENSITIVE);
    private static final Pattern BYTEA_CAST =
            Pattern.compile("\\s*::\\s*(?:pg_catalog\\s*\\.\\s*)?bytea\\b(?!\\s*\\[)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DOLLAR_TAG = Pattern.compile("\\$(?:[A-Za-z_]\\w*)?\\$");

    private PgLiterals() {
    }

    // ------------------------------------------------------------------ SQL 字面量

    /** 改写语句里带类型转换的 PG 数组 / bytea 字面量；没有则原样返回。 */
    public static String rewrite(String sql) {
        // 绝大多数语句在这里就返回了
        if (sql.indexOf("::") < 0 || (sql.indexOf('{') < 0 && !sql.contains("\\x"))) {
            return sql;
        }
        StringBuilder out = null;
        int last = 0;
        int i = 0;
        int length = sql.length();
        while (i < length) {
            char c = sql.charAt(i);
            if (c == '"') {
                int end = sql.indexOf('"', i + 1);
                i = end < 0 ? length : end + 1;
            } else if (c == '$') {
                Matcher tag = DOLLAR_TAG.matcher(sql).region(i, length);
                if (tag.lookingAt()) {
                    int end = sql.indexOf(tag.group(), tag.end());
                    i = end < 0 ? length : end + tag.group().length();
                } else {
                    i++;
                }
            } else if (c == '\'') {
                boolean escape = i > 0 && (sql.charAt(i - 1) == 'E' || sql.charAt(i - 1) == 'e')
                        && (i == 1 || !isIdentifierPart(sql.charAt(i - 2)));
                int end = literalEnd(sql, i, escape);
                if (end < 0) {
                    break;
                }
                String replacement = rewriteLiteral(sql, i, end, escape);
                if (replacement == null) {
                    i = end;
                    continue;
                }
                Matcher cast = castAfter(sql, end);
                if (out == null) {
                    out = new StringBuilder(length + 64);
                }
                out.append(sql, last, escape ? i - 1 : i).append(replacement);
                last = cast.end();
                i = last;
            } else {
                i++;
            }
        }
        return out == null ? sql : out.append(sql, last, length).toString();
    }

    private static Matcher castAfter(String sql, int end) {
        Matcher bytea = BYTEA_CAST.matcher(sql).region(end, sql.length());
        if (bytea.lookingAt()) {
            return bytea;
        }
        Matcher array = ARRAY_CAST.matcher(sql).region(end, sql.length());
        return array.lookingAt() ? array : null;
    }

    /** 返回替换 {@code 字面量::类型} 整体的文本；不需要改写时返回 null。 */
    private static String rewriteLiteral(String sql, int start, int end, boolean escape) {
        Matcher cast = castAfter(sql, end);
        if (cast == null) {
            return null;
        }
        String body = sql.substring(start + 1, end - 1);
        String value = escape ? unescape(body) : body.replace("''", "'");
        if (value == null) {
            return null;
        }
        if (cast.groupCount() == 0) {
            return parseByteaHex(value) == null ? null : "from_hex('" + value.substring(2) + "')";
        }
        ArrayValue array = parseArray(value);
        if (array == null) {
            return null;
        }
        boolean bytea = cast.group(1).equalsIgnoreCase("bytea");
        StringBuilder text = new StringBuilder(value.length() * 2);
        appendSqlList(text, array, bytea);
        // PG 的数组类型不区分维数（int[] 可以装二维数组），DuckDB 区分：维数以字面量为准
        return text.append("::").append(cast.group(1)).append("[]".repeat(array.depth())).toString();
    }

    private static void appendSqlList(StringBuilder out, ArrayValue array, boolean bytea) {
        out.append('[');
        for (int i = 0; i < array.items().size(); i++) {
            if (i > 0) {
                out.append(',');
            }
            Object item = array.items().get(i);
            if (item == null) {
                out.append("NULL");
            } else if (item instanceof ArrayValue nested) {
                appendSqlList(out, nested, bytea);
            } else if (bytea && parseByteaHex((String) item) != null) {
                out.append("from_hex('").append(((String) item).substring(2)).append("')");
            } else {
                out.append('\'').append(((String) item).replace("'", "''")).append('\'');
            }
        }
        out.append(']');
    }

    /** 字符串字面量结束位置（右引号之后）；没有闭合返回 -1。 */
    private static int literalEnd(String sql, int start, boolean escape) {
        for (int i = start + 1; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (escape && c == '\\') {
                i++;
            } else if (c == '\'') {
                if (i + 1 < sql.length() && sql.charAt(i + 1) == '\'') {
                    i++;
                } else {
                    return i + 1;
                }
            }
        }
        return -1;
    }

    /** 还原 {@code E'...'} 的内容；遇到八进制、Unicode 等少见转义返回 null（保持原样，不猜）。 */
    private static String unescape(String body) {
        StringBuilder out = new StringBuilder(body.length());
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '\'') {
                i++;    // 引号在字面量内部总是成对出现
                out.append('\'');
            } else if (c != '\\') {
                out.append(c);
            } else {
                char next = body.charAt(++i);
                switch (next) {
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    case 'x', 'u', 'U', '0', '1', '2', '3', '4', '5', '6', '7' -> {
                        return null;
                    }
                    default -> out.append(next);
                }
            }
        }
        return out.toString();
    }

    private static boolean isIdentifierPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    // ------------------------------------------------------------------ 文本参数

    /**
     * 语句里 {@code $n} 紧跟的类型转换；DuckDB 推不出参数类型时（{@code $1::integer[]} 就是如此）用它判断。
     *
     * @return {@code bytea}、以 {@code []} 结尾的数组类型名，或 null
     */
    public static String castTypeOfParameter(String sql, int parameterIndex) {
        Matcher position = Pattern.compile("\\$" + parameterIndex + "(?!\\d)").matcher(sql);
        while (position.find()) {
            Matcher cast = castAfter(sql, position.end());
            if (cast != null) {
                return cast.groupCount() == 0 ? "BYTEA" : cast.group(1) + "[]";
            }
        }
        return null;
    }

    /** PG 数组文本 → DuckDB 列表文本；不是合法的 PG 数组文本时返回 null。 */
    public static String arrayParameterToDuckDb(String text, boolean bytea) {
        ArrayValue array = parseArray(text);
        if (array == null) {
            return null;
        }
        StringBuilder out = new StringBuilder(text.length() * 2);
        appendListText(out, array, bytea);
        return out.toString();
    }

    private static void appendListText(StringBuilder out, ArrayValue array, boolean bytea) {
        out.append('[');
        for (int i = 0; i < array.items().size(); i++) {
            if (i > 0) {
                out.append(", ");
            }
            Object item = array.items().get(i);
            if (item == null) {
                out.append("NULL");
            } else if (item instanceof ArrayValue nested) {
                appendListText(out, nested, bytea);
            } else {
                String value = (String) item;
                byte[] bytes = bytea ? parseByteaHex(value) : null;
                if (bytes != null) {
                    StringBuilder hex = new StringBuilder(bytes.length * 4);
                    for (byte b : bytes) {
                        hex.append(String.format("\\x%02X", b));
                    }
                    value = hex.toString();
                }
                out.append('"').append(value.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
            }
        }
        out.append(']');
    }

    /** {@code \x} 开头、其余全是成对十六进制数字的 bytea 文本 → 字节；其它写法返回 null。 */
    public static byte[] parseByteaHex(String text) {
        if (!text.startsWith("\\x") || text.length() % 2 != 0) {
            return null;
        }
        byte[] bytes = new byte[text.length() / 2 - 1];
        for (int i = 0; i < bytes.length; i++) {
            int high = hexDigit(text.charAt(i * 2 + 2));
            int low = hexDigit(text.charAt(i * 2 + 3));
            if (high < 0 || low < 0) {
                return null;
            }
            bytes[i] = (byte) (high << 4 | low);
        }
        return bytes;
    }

    private static int hexDigit(char c) {
        return c < 128 ? Character.digit(c, 16) : -1;
    }

    /**
     * bytea 的文本参数 → 字节：{@code \x} 十六进制，或 PG 的转义格式
     * （{@code \\} 与三位八进制 {@code \ooo}，其余字符按 UTF-8）。
     */
    public static byte[] byteaParameter(String text) {
        byte[] hex = parseByteaHex(text);
        if (hex != null) {
            return hex;
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(text.length());
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < raw.length; i++) {
            if (raw[i] != '\\') {
                out.write(raw[i]);
            } else if (i + 1 < raw.length && raw[i + 1] == '\\') {
                out.write('\\');
                i++;
            } else if (i + 3 < raw.length && raw[i + 1] >= '0' && raw[i + 1] <= '3'
                    && isOctal(raw[i + 2]) && isOctal(raw[i + 3])) {
                out.write((raw[i + 1] - '0') << 6 | (raw[i + 2] - '0') << 3 | (raw[i + 3] - '0'));
                i += 3;
            } else {
                return null;    // 不是 PG 的写法（例如 DuckDB 的 \x00\xFF）：交给 DuckDB 解析
            }
        }
        return out.toByteArray();
    }

    private static boolean isOctal(byte b) {
        return b >= '0' && b <= '7';
    }

    // ------------------------------------------------------------------ PG 数组文本

    /** 元素是 String、null（SQL NULL）或嵌套的 ArrayValue。 */
    private record ArrayValue(List<Object> items) {
        int depth() {
            return !items.isEmpty() && items.get(0) instanceof ArrayValue nested ? nested.depth() + 1 : 1;
        }
    }

    private static ArrayValue parseArray(String text) {
        String trimmed = text.trim();
        if (!trimmed.startsWith("{")) {
            return null;
        }
        int[] position = {0};
        ArrayValue array = parseArray(trimmed, position);
        return array != null && position[0] == trimmed.length() ? array : null;
    }

    private static ArrayValue parseArray(String text, int[] position) {
        List<Object> items = new ArrayList<>();
        int i = skipSpaces(text, position[0] + 1);
        if (i < text.length() && text.charAt(i) == '}') {
            position[0] = i + 1;
            return new ArrayValue(items);
        }
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '{') {
                position[0] = i;
                ArrayValue nested = parseArray(text, position);
                if (nested == null) {
                    return null;
                }
                items.add(nested);
                i = position[0];
            } else if (c == '"') {
                StringBuilder value = new StringBuilder();
                for (i++; i < text.length() && text.charAt(i) != '"'; i++) {
                    if (text.charAt(i) == '\\' && ++i >= text.length()) {
                        return null;
                    }
                    value.append(text.charAt(i));
                }
                if (i >= text.length()) {
                    return null;
                }
                i++;
                items.add(value.toString());
            } else {
                StringBuilder value = new StringBuilder();
                boolean escaped = false;
                for (; i < text.length() && ",{}\"".indexOf(text.charAt(i)) < 0; i++) {
                    if (text.charAt(i) == '\\') {
                        escaped = true;
                        if (++i >= text.length()) {
                            return null;
                        }
                    }
                    value.append(text.charAt(i));
                }
                String element = value.toString().trim();
                if (element.isEmpty()) {
                    return null;
                }
                items.add(!escaped && element.equalsIgnoreCase("NULL") ? null : element);
            }
            i = skipSpaces(text, i);
            if (i >= text.length()) {
                return null;
            }
            char separator = text.charAt(i);
            if (separator == '}') {
                position[0] = i + 1;
                return new ArrayValue(items);
            }
            if (separator != ',') {
                return null;
            }
            i = skipSpaces(text, i + 1);
        }
        return null;
    }

    private static int skipSpaces(String text, int i) {
        while (i < text.length() && Character.isWhitespace(text.charAt(i))) {
            i++;
        }
        return i;
    }
}
