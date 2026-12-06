package org.slackerdb.installer.internal.engine;

import java.util.Comparator;
import java.util.List;
import java.util.Set;

/** 日志打码：把敏感字段的明文替换为 {@code ******}。 */
public final class Redactor {

    public static final String MASK = "******";

    private final List<String> secrets;

    public Redactor(Set<String> secrets) {
        this.secrets = secrets.stream().filter(s -> s != null && s.length() >= 3)
                .sorted(Comparator.comparingInt(String::length).reversed()).toList();
    }

    public String apply(String text) {
        if (text == null || secrets.isEmpty()) {
            return text;
        }
        String out = text;
        for (String s : secrets) {
            out = out.replace(s, MASK);
        }
        return out;
    }
}
