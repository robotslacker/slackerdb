package org.slackerdb.dbinstall.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 修改 {@code key=value} 格式的配置文件：只替换指定键的值，注释、顺序和其他键保持不变；没有的键追加在末尾。
 * 用于 alterDatabase：用户手工加在 conf 里的其他键不会丢。
 */
public final class KvEditor {

    private KvEditor() {
    }

    /**
     * @param text    原文件内容
     * @param changes 键 → 新值；值为 null 表示删除这个键
     */
    public static String apply(String text, Map<String, String> changes) {
        Map<String, String> left = new LinkedHashMap<>(changes);
        Set<String> seen = new LinkedHashSet<>();
        List<String> out = new ArrayList<>();
        for (String line : text.split("\n", -1)) {
            String t = line.trim();
            int eq = t.indexOf('=');
            if (t.isEmpty() || t.startsWith("#") || eq <= 0) {
                out.add(line);
                continue;
            }
            String key = t.substring(0, eq).trim();
            if (!changes.containsKey(key)) {
                out.add(line);
                continue;
            }
            if (seen.add(key)) {
                String v = changes.get(key);
                if (v != null) {
                    out.add(key + "=" + v);
                }
            }
            left.remove(key);
        }
        while (!out.isEmpty() && out.getLast().isEmpty()) {
            out.removeLast();
        }
        left.forEach((k, v) -> {
            if (v != null) {
                out.add(k + "=" + v);
            }
        });
        return String.join("\n", out) + "\n";
    }

    /** 读出全部键值（后出现的覆盖先出现的）。 */
    public static Map<String, String> parse(String text) {
        Map<String, String> m = new LinkedHashMap<>();
        for (String line : text.split("\n")) {
            String t = line.trim();
            int eq = t.indexOf('=');
            if (t.isEmpty() || t.startsWith("#") || eq <= 0) {
                continue;
            }
            m.put(t.substring(0, eq).trim(), t.substring(eq + 1).trim());
        }
        return m;
    }
}
