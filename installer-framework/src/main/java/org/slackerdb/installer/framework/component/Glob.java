package org.slackerdb.installer.framework.component;

import java.util.regex.Pattern;

/**
 * 以 {@code /} 分隔的相对路径匹配：{@code **} 跨目录，{@code *} 不跨目录，{@code ?} 单个字符。
 * 例：{@code jdk/**}、{@code jlib/slackerdb-dbserver-*.jar}、{@code bin/dbserver.*}。
 */
public final class Glob {

    private final String glob;
    private final Pattern pattern;

    private Glob(String glob) {
        this.glob = glob;
        this.pattern = Pattern.compile(toRegex(normalize(glob)));
    }

    public static Glob of(String glob) {
        return new Glob(glob);
    }

    public boolean matches(String relativePath) {
        return pattern.matcher(normalize(relativePath)).matches();
    }

    public String glob() {
        return glob;
    }

    static String normalize(String p) {
        String s = p.replace('\\', '/');
        while (s.startsWith("./")) {
            s = s.substring(2);
        }
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    static String toRegex(String glob) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < glob.length()) {
            char c = glob.charAt(i);
            if (c == '*') {
                boolean dbl = i + 1 < glob.length() && glob.charAt(i + 1) == '*';
                if (dbl) {
                    boolean slash = i + 2 < glob.length() && glob.charAt(i + 2) == '/';
                    if (slash) {
                        sb.append("(?:.*/)?");
                        i += 3;
                    } else {
                        sb.append(".*");
                        i += 2;
                    }
                } else {
                    sb.append("[^/]*");
                    i++;
                }
            } else if (c == '?') {
                sb.append("[^/]");
                i++;
            } else {
                sb.append(Pattern.quote(String.valueOf(c)));
                i++;
            }
        }
        return sb.toString();
    }

    @Override
    public String toString() {
        return glob;
    }
}
