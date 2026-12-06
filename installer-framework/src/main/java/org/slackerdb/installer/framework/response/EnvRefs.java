package org.slackerdb.installer.framework.response;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 环境变量引用：字段的<b>整个值</b>写成 {@code ${env:NAME}} 时，执行时取环境变量 NAME 的值。
 * 只支持文本字段；引用在保存时原样保留。
 */
public final class EnvRefs {

    private static final Pattern REF = Pattern.compile("^\\$\\{env:([A-Za-z_][A-Za-z0-9_]*)}$");

    private EnvRefs() {
    }

    public static boolean isRef(String value) {
        return value != null && REF.matcher(value.trim()).matches();
    }

    public static Optional<String> varName(String value) {
        if (value == null) {
            return Optional.empty();
        }
        Matcher m = REF.matcher(value.trim());
        return m.matches() ? Optional.of(m.group(1)) : Optional.empty();
    }

    /**
     * 解析：不是引用时原样返回；引用的变量未定义时抛 {@link IllegalStateException}。
     */
    public static String resolve(String value, Function<String, String> env) {
        Optional<String> name = varName(value);
        if (name.isEmpty()) {
            return value;
        }
        String v = env.apply(name.get());
        if (v == null) {
            throw new IllegalStateException("环境变量 " + name.get() + " 未定义");
        }
        return v;
    }

    /** 模型中引用了但未定义的环境变量（路径：变量名）。 */
    public static List<FieldError> undefined(Object spec, Function<String, String> env) {
        List<FieldError> out = new ArrayList<>();
        SpecFields.visitLeaves(spec, (path, field, value) -> {
            if (value instanceof String s) {
                varName(s).ifPresent(n -> {
                    if (env.apply(n) == null) {
                        out.add(new FieldError(path, "引用的环境变量 " + n + " 未定义", FieldError.Kind.MISSING));
                    }
                });
            }
        });
        return out;
    }
}
