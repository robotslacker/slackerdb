package org.slackerdb.installer.internal.target;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 目标机路径（字符串）的归一化与比较。
 *
 * <p>目标机可能是远程 Linux，不能用本机的 {@link java.nio.file.Path} 语义；这里统一用 {@code /} 分隔，
 * 保留 Windows 盘符（{@code C:/...}）。</p>
 */
public final class TargetPaths {

    private TargetPaths() {
    }

    public static String normalize(String path) {
        if (path == null || path.isEmpty()) {
            return path;
        }
        String p = path.replace('\\', '/');
        String prefix = "";
        if (p.length() >= 2 && p.charAt(1) == ':') {
            prefix = p.substring(0, 2);
            p = p.substring(2);
        }
        // UNC：//server/share 必须保留两个前导斜杠，不能按普通绝对路径折叠成一个
        boolean unc = prefix.isEmpty() && p.startsWith("//");
        boolean absolute = p.startsWith("/");
        Deque<String> parts = new ArrayDeque<>();
        for (String seg : p.split("/")) {
            if (seg.isEmpty() || seg.equals(".")) {
                continue;
            }
            if (seg.equals("..")) {
                if (!parts.isEmpty() && !parts.peekLast().equals("..")) {
                    parts.removeLast();
                } else if (!absolute) {
                    parts.addLast("..");
                }
                continue;
            }
            parts.addLast(seg);
        }
        String joined = String.join("/", parts);
        return prefix + (unc ? "//" : (absolute ? "/" : "")) + joined;
    }

    /** {@code child} 等于 {@code parent} 或位于其下。Windows 路径比较不区分大小写。 */
    public static boolean isSameOrUnder(String child, String parent) {
        String c = normalize(child);
        String p = normalize(parent);
        boolean ignoreCase = isWindowsPath(c) || isWindowsPath(p);
        if (equalsPath(c, p, ignoreCase)) {
            return true;
        }
        String base = p.endsWith("/") ? p : p + "/";
        return c.regionMatches(ignoreCase, 0, base, 0, base.length());
    }

    private static boolean equalsPath(String a, String b, boolean ignoreCase) {
        return ignoreCase ? a.equalsIgnoreCase(b) : a.equals(b);
    }

    /**
     * 是否是 Windows 路径：盘符路径（{@code C:...}）或 UNC 路径（{@code //server/share}）。
     *
     * <p>Windows 文件系统不区分大小写，数据红线与“安装目录不能放在数据目录里”的判断必须同样处理，
     * 否则 {@code C:/App} 和 {@code c:/app/data} 会被当成两个目录，回滚时可能误删数据。</p>
     */
    private static boolean isWindowsPath(String path) {
        return (path.length() >= 2 && Character.isLetter(path.charAt(0)) && path.charAt(1) == ':')
                || path.startsWith("//");
    }

    public static String join(String dir, String relative) {
        if (relative == null || relative.isEmpty()) {
            return normalize(dir);
        }
        return normalize(dir + "/" + relative);
    }

    public static String parent(String path) {
        String n = normalize(path);
        if (n.startsWith("//")) {
            int share = n.indexOf('/', 2);
            if (share < 0 || n.indexOf('/', share + 1) < 0) {
                return null; // UNC 服务器 / 共享根再往上不是可写路径
            }
        }
        int i = n.lastIndexOf('/');
        if (i < 0) {
            return null;
        }
        if (i == 0) {
            return n.length() > 1 ? "/" : null;
        }
        if (i == 2 && n.charAt(1) == ':') {
            return n.length() == 3 ? null : n.substring(0, 3);
        }
        return n.substring(0, i);
    }

    public static String fileName(String path) {
        String n = normalize(path);
        int i = n.lastIndexOf('/');
        return i < 0 ? n : n.substring(i + 1);
    }

    /** POSIX 绝对路径或 Windows 盘符路径。 */
    public static boolean isAbsolute(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        String p = path.replace('\\', '/');
        return p.startsWith("/") || (p.length() >= 3 && Character.isLetter(p.charAt(0))
                && p.charAt(1) == ':' && p.charAt(2) == '/');
    }

    /** 是否是根目录（{@code /}、{@code C:/}、{@code //server/share}）：框架拒绝把根目录当作安装目录或删除目标。 */
    public static boolean isRoot(String path) {
        String n = normalize(path);
        if (n.equals("/") || (n.length() == 3 && n.charAt(1) == ':' && n.charAt(2) == '/')
                || (n.length() == 2 && n.charAt(1) == ':')) {
            return true;
        }
        // UNC 共享根：//server/share（再往下的子目录才是可以删除的）
        if (n.startsWith("//")) {
            int share = n.indexOf('/', 2);
            return share < 0 || n.indexOf('/', share + 1) < 0;
        }
        return false;
    }
}
