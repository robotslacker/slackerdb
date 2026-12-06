package org.slackerdb.installer.framework.response;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Function;

/** {@link Secret} 字段的处理：收集明文用于日志打码。 */
public final class Secrets {

    public static final String MASK = "******";

    private Secrets() {
    }

    /** 敏感字段解析后的明文值（含 {@code ${env:}} 解析结果），供 {@code Redactor} 打码。 */
    public static Set<String> plaintextValues(Object spec, Function<String, String> env) {
        Set<String> out = new LinkedHashSet<>();
        SpecFields.visitLeaves(spec, (path, field, value) -> {
            if (field != null && field.isAnnotationPresent(Secret.class) && value instanceof String s && !s.isBlank()) {
                String plain = s;
                if (EnvRefs.isRef(s)) {
                    plain = env.apply(EnvRefs.varName(s).orElseThrow());
                }
                if (plain != null && plain.length() >= 3) {
                    out.add(plain);
                }
            }
        });
        return out;
    }
}
