package org.slackerdb.dbsyncer.source.postgres;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * PostgreSQL 值的文本形式 → 写入目标的值。快照（按列读 {@code ::text}）和 pgoutput（文本格式的元组）都走这里，
 * 两条路径的输入是同一个类型输出函数的结果，所以写进目标的值相同。
 *
 * <p>日期时间不转成 {@code java.time}：{@code LocalTime} 不能表示 {@code 24:00:00}，
 * {@code java.sql.Time} 丢小数秒，{@code LocalDate} 等放不下 {@code infinity} 与公元前。
 * 这里交给 DuckDB 的文本解析（写入时按 VARCHAR 绑定、由目标列类型转换），只把 PG 的公元前写法
 * 改成 DuckDB 认的写法：DuckDB 不认 {@code 0044-03-15 BC}，而 {@code 1500-01-01 00:00:00 BC}
 * 会被静默当成公元后，所以必须改写成 {@code 1500-01-01 (BC) 00:00:00}。</p>
 *
 * <p>前提是两边会话的输出设置相同：pgjdbc 对普通连接和复制连接都设 {@code DateStyle=ISO}、
 * {@code extra_float_digits=3}，{@code IntervalStyle}、{@code bytea_output} 取服务器默认值。</p>
 */
public final class PgValues {

    static final int BOOL = 16;
    static final int BYTEA = 17;
    static final int INT8 = 20;
    static final int INT2 = 21;
    static final int INT4 = 23;
    static final int OID = 26;
    static final int FLOAT4 = 700;
    static final int FLOAT8 = 701;
    static final int MONEY = 790;
    static final int DATE = 1082;
    static final int TIMESTAMP = 1114;
    static final int TIMESTAMPTZ = 1184;
    static final int NUMERIC = 1700;
    static final int UUID_OID = 2950;

    private PgValues() {
    }

    /**
     * @param baseTypeOid 列的类型 OID；域类型要先换成基础类型
     * @param moneyScale  {@code money} 的小数位数（随 {@code lc_monetary}，见 {@link #moneyScaleQuery()}）
     */
    public static Object convert(int baseTypeOid, String text, int moneyScale) {
        if (text == null) {
            return null;
        }
        try {
            return switch (baseTypeOid) {
                case BOOL -> "t".equals(text) || "true".equalsIgnoreCase(text);
                case BYTEA -> decodeBytea(text);
                case INT2, INT4, INT8, OID -> Long.parseLong(text.trim());
                case FLOAT4 -> Float.parseFloat(text.trim());
                case FLOAT8 -> Double.parseDouble(text.trim());
                // NaN / Infinity 放不进 DECIMAL：保留文本，写入时由 DuckDB 报错（不静默变 NULL）
                case NUMERIC -> new BigDecimal(text.trim());
                case MONEY -> parseMoney(text, moneyScale);
                case DATE, TIMESTAMP, TIMESTAMPTZ -> normalizeEra(text);
                case UUID_OID -> UUID.fromString(text.trim());
                default -> text;
            };
        } catch (RuntimeException e) {
            return text;
        }
    }

    /** {@code money} 转 {@code numeric} 的小数位数就是 {@code lc_monetary} 的位数。 */
    public static String moneyScaleQuery() {
        return "SELECT scale('1'::money::numeric)";
    }

    /**
     * {@code money} 的文本随 {@code lc_monetary} 变化（{@code $1,234.56}、{@code 1.234,56 €}、{@code -$1.00}、
     * {@code ($1.00)}）。取出全部数字按已知的小数位数还原，符号看 {@code -} 或括号，与分隔符写法无关。
     */
    static BigDecimal parseMoney(String text, int scale) {
        StringBuilder digits = new StringBuilder();
        boolean negative = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
            } else if (c == '-' || c == '(') {
                negative = true;
            }
        }
        if (digits.isEmpty()) {
            throw new NumberFormatException("no digits in money value [" + text + "]");
        }
        BigDecimal value = new BigDecimal(new BigInteger(digits.toString()), Math.max(0, scale));
        return negative ? value.negate() : value;
    }

    /**
     * 公元前：{@code 0044-03-15 BC} → {@code 0044-03-15 (BC)}，
     * {@code 1500-01-01 00:00:00+00 BC} → {@code 1500-01-01 (BC) 00:00:00+00}。
     */
    static String normalizeEra(String text) {
        String value = text.trim();
        if (!value.endsWith(" BC")) {
            return value;
        }
        value = value.substring(0, value.length() - 3);
        int space = value.indexOf(' ');
        return space < 0 ? value + " (BC)" : value.substring(0, space) + " (BC)" + value.substring(space);
    }

    /** {@code bytea}：十六进制（{@code \x0102}，默认）或转义格式（{@code bytea_output = escape}）。 */
    static byte[] decodeBytea(String text) {
        if (text.startsWith("\\x")) {
            String hex = text.substring(2);
            byte[] result = new byte[hex.length() / 2];
            for (int i = 0; i < result.length; i++) {
                result[i] = (byte) Integer.parseInt(hex, 2 * i, 2 * i + 2, 16);
            }
            return result;
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c != '\\') {
                byte[] bytes = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                out.write(bytes, 0, bytes.length);
            } else if (i + 1 < text.length() && text.charAt(i + 1) == '\\') {
                out.write('\\');
                i++;
            } else {
                out.write(Integer.parseInt(text, i + 1, i + 4, 8));
                i += 3;
            }
        }
        return out.toByteArray();
    }
}
