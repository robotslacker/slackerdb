package org.slackerdb.common.utils;

/**
 * 会话号的展示与解析。
 *
 * <p>会话号是随机 31 位正数，十进制最多 10 位，人工抄写/输入都很痛苦。对外展示统一用
 * <b>小写十六进制、不带前缀</b>（例如 {@code 1a2b3c4d}，最多 8 位）；解析时同时接受
 * {@code 0x1a2b3c4d} 这种带前缀的写法。线上的 PG 协议字段仍然是 int，不受影响。</p>
 *
 * <p>十六进制在大小写上都接受，但输出固定小写，避免同一会话在不同日志里出现两种拼写。</p>
 */
public final class SessionId {

    private SessionId() {
    }

    /** 对外展示用的短写：小写十六进制，不带 {@code 0x}。 */
    public static String format(int sessionId) {
        return Integer.toHexString(sessionId);
    }

    /** 带 {@code 0x} 前缀的形式，用于文档或需要显式标明进制的场合。 */
    public static String formatPrefixed(int sessionId) {
        return "0x" + format(sessionId);
    }

    /**
     * 解析十六进制会话号（可带 {@code 0x}/{@code 0X} 前缀）。
     *
     * @return 解析结果；不是合法 31 位正整数时返回 {@code null}
     */
    public static Integer parseHex(String text) {
        if (text == null) {
            return null;
        }
        String value = text.trim();
        if (value.startsWith("0x") || value.startsWith("0X")) {
            value = value.substring(2);
        }
        if (value.isEmpty()) {
            return null;
        }
        for (int i = 0; i < value.length(); i++) {
            if (Character.digit(value.charAt(i), 16) < 0) {
                return null;
            }
        }
        try {
            long parsed = Long.parseLong(value, 16);
            // 会话号是 31 位正数：超出范围的值在 int 上会变成负数，不能接受。
            return parsed > 0 && parsed <= Integer.MAX_VALUE ? (int) parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 解析十进制会话号；不是合法 31 位正整数时返回 {@code null}。 */
    public static Integer parseDecimal(String text) {
        if (text == null) {
            return null;
        }
        String value = text.trim();
        if (value.isEmpty()) {
            return null;
        }
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isDigit(value.charAt(i))) {
                return null;
            }
        }
        try {
            long parsed = Long.parseLong(value, 10);
            return parsed > 0 && parsed <= Integer.MAX_VALUE ? (int) parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
