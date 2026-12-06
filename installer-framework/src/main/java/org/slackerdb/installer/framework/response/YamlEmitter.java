package org.slackerdb.installer.framework.response;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 小型 YAML 输出器：保持字段顺序、支持行尾注释，输出稳定、便于比较差异。
 *
 * <p>输入树由 {@code Map<String, Object>}（有序）、{@code List}、标量和 {@link Commented} 组成。</p>
 */
public final class YamlEmitter {

    /** 带注释的值；{@code value} 为 null 时输出为空值（{@code key:   # 注释}）。 */
    public record Commented(Object value, String comment) {
    }

    private static final Pattern PLAIN = Pattern.compile("[A-Za-z0-9_./~@+\\-][A-Za-z0-9_./~@+:=,\\- ]*");
    private static final Pattern NUMBER_LIKE = Pattern.compile("[-+]?(\\d[\\d_]*)?(\\.\\d*)?([eE][-+]?\\d+)?");
    private static final List<String> RESERVED = List.of("true", "false", "null", "yes", "no", "on", "off", "y", "n", "~");

    private YamlEmitter() {
    }

    public static String emit(Map<String, Object> root) {
        StringBuilder sb = new StringBuilder();
        emitMap(root, 0, sb);
        return sb.toString();
    }

    private static void emitMap(Map<String, Object> map, int indent, StringBuilder sb) {
        for (Map.Entry<String, Object> e : map.entrySet()) {
            emitEntry(e.getKey(), e.getValue(), indent, sb);
        }
    }

    @SuppressWarnings("unchecked")
    private static void emitEntry(String key, Object value, int indent, StringBuilder sb) {
        String comment = null;
        if (value instanceof Commented c) {
            comment = c.comment();
            value = c.value();
        }
        String pad = " ".repeat(indent);
        if (value instanceof Map<?, ?> m && !m.isEmpty()) {
            sb.append(pad).append(key).append(':').append(commentSuffix(comment)).append('\n');
            emitMap((Map<String, Object>) m, indent + 2, sb);
        } else if (value instanceof Collection<?> c && !c.isEmpty()) {
            sb.append(pad).append(key).append(':').append(commentSuffix(comment)).append('\n');
            emitList(c, indent + 2, sb);
        } else {
            sb.append(pad).append(key).append(':');
            String s = inline(value);
            if (!s.isEmpty()) {
                sb.append(' ').append(s);
            }
            sb.append(commentSuffix(comment)).append('\n');
        }
    }

    @SuppressWarnings("unchecked")
    private static void emitList(Collection<?> list, int indent, StringBuilder sb) {
        String pad = " ".repeat(indent);
        for (Object item : list) {
            if (item instanceof Map<?, ?> m && !m.isEmpty()) {
                StringBuilder inner = new StringBuilder();
                emitMap((Map<String, Object>) m, indent + 2, inner);
                String text = inner.toString();
                // 第一行接在 "- " 后面
                sb.append(pad).append("- ").append(text.substring(indent + 2));
            } else {
                sb.append(pad).append("- ").append(inline(item)).append('\n');
            }
        }
    }

    private static String commentSuffix(String comment) {
        return comment == null || comment.isEmpty() ? "" : "   # " + comment;
    }

    private static String inline(Object v) {
        if (v == null) {
            return "";
        }
        if (v instanceof Map<?, ?>) {
            return "{}";
        }
        if (v instanceof Collection<?>) {
            return "[]";
        }
        if (v instanceof Boolean || v instanceof Number) {
            return v.toString();
        }
        if (v instanceof Enum<?> e) {
            return e.name().toLowerCase(Locale.ROOT);
        }
        return scalar(v.toString());
    }

    /** 字符串标量：安全时原样输出，否则用双引号并转义。 */
    public static String scalar(String s) {
        if (s.isEmpty()) {
            return "\"\"";
        }
        boolean plain = PLAIN.matcher(s).matches() && !s.endsWith(" ") && !s.contains(": ") && !s.contains(" #")
                && !RESERVED.contains(s.toLowerCase(Locale.ROOT)) && !NUMBER_LIKE.matcher(s).matches()
                && !s.startsWith("-") && !s.endsWith(":");
        if (plain) {
            return s;
        }
        StringBuilder sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\x%02x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }
}
