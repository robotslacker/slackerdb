package org.slackerdb.installer.framework.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code key=value} 配置文件编辑（F-CFG-02）：只改指定的键，保留注释、空行和原有顺序；
 * 不存在的键追加到文件末尾。{@code #} 开头的行是注释。
 */
public final class KvConf {

    private static final Pattern KV = Pattern.compile("^(\\s*)([A-Za-z0-9_.\\-]+)(\\s*=\\s*)(.*)$");

    private final List<String> lines;
    private final String newline;

    private KvConf(List<String> lines, String newline) {
        this.lines = lines;
        this.newline = newline;
    }

    public static KvConf parse(String text) {
        String nl = text.contains("\r\n") ? "\r\n" : "\n";
        List<String> lines = new ArrayList<>(List.of(text.split("\r?\n", -1)));
        if (!lines.isEmpty() && lines.getLast().isEmpty()) {
            lines.removeLast();
        }
        return new KvConf(lines, nl);
    }

    public static KvConf empty() {
        return new KvConf(new ArrayList<>(), "\n");
    }

    public Optional<String> get(String key) {
        for (String l : lines) {
            Matcher m = KV.matcher(l);
            if (m.matches() && m.group(2).equals(key)) {
                return Optional.of(m.group(4).trim());
            }
        }
        return Optional.empty();
    }

    /** 所有键值（同名键取第一个）。 */
    public Map<String, String> asMap() {
        Map<String, String> out = new LinkedHashMap<>();
        for (String l : lines) {
            Matcher m = KV.matcher(l);
            if (m.matches()) {
                out.putIfAbsent(m.group(2), m.group(4).trim());
            }
        }
        return out;
    }

    public KvConf set(String key, String value) {
        for (int i = 0; i < lines.size(); i++) {
            Matcher m = KV.matcher(lines.get(i));
            if (m.matches() && m.group(2).equals(key)) {
                lines.set(i, m.group(1) + key + m.group(3) + (value == null ? "" : value));
                return this;
            }
        }
        lines.add(key + "=" + (value == null ? "" : value));
        return this;
    }

    public KvConf setAll(Map<String, String> values) {
        values.forEach(this::set);
        return this;
    }

    public String render() {
        return String.join(newline, lines) + newline;
    }

    @Override
    public String toString() {
        return render();
    }
}
