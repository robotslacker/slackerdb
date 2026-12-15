package org.slackerdb.installer.internal.target;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Windows 路径限制检查：保留设备名、非法字符、结尾的点或空格、260 字符（MAX_PATH）上限。
 *
 * <p>Java 自己的文件 API 会自动加 {@code \\?\} 前缀处理长路径，但解压用的 tar.exe、
 * WinSW、cmd 和产品自己的程序不会，所以安装前就要拦住。</p>
 */
public final class WindowsPaths {

    /** MAX_PATH 为 260，含结尾的 NUL，可用 259 个字符。 */
    public static final int MAX_PATH = 259;

    private static final Set<String> RESERVED = Set.of("CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9");

    private WindowsPaths() {
    }

    /** 单个路径段的问题；没有问题返回 null。 */
    public static String segmentProblem(String segment) {
        if (segment.isEmpty()) {
            return null;
        }
        String base = segment;
        int dot = base.indexOf('.');
        if (dot >= 0) {
            base = base.substring(0, dot);
        }
        if (RESERVED.contains(base.trim().toUpperCase(Locale.ROOT))) {
            return "reserved";
        }
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (c < 32 || "<>:\"|?*".indexOf(c) >= 0) {
                return "char";
            }
        }
        char last = segment.charAt(segment.length() - 1);
        if (last == '.' || last == ' ') {
            return "trailing";
        }
        return null;
    }

    /** 绝对路径（{@code C:/a/b}）的问题列表，每项形如 {@code reserved:CON}。盘符部分不检查。 */
    public static List<String> problems(String path) {
        List<String> out = new ArrayList<>();
        String p = TargetPaths.normalize(path);
        if (p.length() >= 2 && p.charAt(1) == ':') {
            p = p.substring(2);
        }
        for (String seg : p.split("/")) {
            String problem = segmentProblem(seg);
            if (problem != null) {
                out.add(problem + ":" + seg);
            }
        }
        return out;
    }

    /** {@code dir} 加上最长的相对路径后是否超过上限。 */
    public static boolean tooLong(String dir, int longestRelative) {
        return TargetPaths.normalize(dir).length() + 1 + longestRelative > MAX_PATH;
    }
}
