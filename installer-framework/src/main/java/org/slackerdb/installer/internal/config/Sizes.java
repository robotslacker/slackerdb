package org.slackerdb.installer.internal.config;

import org.slackerdb.installer.internal.i18n.I18n;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 容量的解析与显示：{@code 512M}、{@code 8G}、{@code 1.5GB}、{@code 1024}（字节）。 */
public final class Sizes {

    private static final Pattern SIZE = Pattern.compile("^\\s*(\\d+(?:\\.\\d+)?)\\s*([KMGTP]?)(I?B)?\\s*$",
            Pattern.CASE_INSENSITIVE);

    private Sizes() {
    }

    /** 解析为字节数；格式不对时返回 -1。 */
    public static long parse(String text) {
        if (text == null) {
            return -1;
        }
        Matcher m = SIZE.matcher(text);
        if (!m.matches()) {
            return -1;
        }
        double n = Double.parseDouble(m.group(1));
        int exp = switch (m.group(2).toUpperCase(Locale.ROOT)) {
            case "K" -> 1;
            case "M" -> 2;
            case "G" -> 3;
            case "T" -> 4;
            case "P" -> 5;
            default -> 0;
        };
        return (long) (n * Math.pow(1024, exp));
    }

    public static String human(long bytes) {
        if (bytes < 0) {
            return I18n.t("common.unknown");
        }
        String[] units = {"B", "KB", "MB", "GB", "TB"};
        double v = bytes;
        int u = 0;
        while (v >= 1024 && u < units.length - 1) {
            v /= 1024;
            u++;
        }
        return u == 0 ? bytes + " B" : String.format(Locale.ROOT, "%.1f %s", v, units[u]);
    }
}
