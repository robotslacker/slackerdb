package org.slackerdb.installer.framework.target;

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
        return prefix + (absolute ? "/" : "") + joined;
    }

    /** {@code child} 等于 {@code parent} 或位于其下。 */
    public static boolean isSameOrUnder(String child, String parent) {
        String c = normalize(child);
        String p = normalize(parent);
        if (c.equals(p)) {
            return true;
        }
        String base = p.endsWith("/") ? p : p + "/";
        return c.startsWith(base);
    }

    public static String join(String dir, String relative) {
        if (relative == null || relative.isEmpty()) {
            return normalize(dir);
        }
        return normalize(dir + "/" + relative);
    }

    public static String parent(String path) {
        String n = normalize(path);
        int i = n.lastIndexOf('/');
        if (i < 0) {
            return null;
        }
        if (i == 0) {
            return n.length() > 1 ? "/" : null;
        }
        if (i == 2 && n.charAt(1) == ':') {
            return n.substring(0, 3);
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

    /** 是否是根目录（{@code /} 或 {@code C:/}）：框架拒绝把根目录当作安装目录或删除目标。 */
    public static boolean isRoot(String path) {
        String n = normalize(path);
        return n.equals("/") || (n.length() == 3 && n.charAt(1) == ':' && n.charAt(2) == '/')
                || (n.length() == 2 && n.charAt(1) == ':');
    }
}
