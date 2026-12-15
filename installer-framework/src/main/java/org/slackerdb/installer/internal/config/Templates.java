package org.slackerdb.installer.internal.config;

import org.slackerdb.installer.internal.i18n.I18n;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code ${name}} 占位符模板（F-CFG-01）。{@code $${} 输出字面量 {@code ${}；遇到未定义变量直接报错。
 * {@code ${env:...}} 形式不在此处理（那是响应文件的环境变量引用）。
 */
public final class Templates {

    private static final Pattern VAR = Pattern.compile("\\$\\$\\{|\\$\\{([A-Za-z0-9_.\\-]+)}");

    private Templates() {
    }

    public static String render(String template, Map<String, ?> vars) {
        Matcher m = VAR.matcher(template);
        StringBuilder sb = new StringBuilder();
        Set<String> missing = new LinkedHashSet<>();
        while (m.find()) {
            String replacement;
            if (m.group(1) == null) {
                replacement = "${";
            } else {
                String name = m.group(1);
                if (!vars.containsKey(name) || vars.get(name) == null) {
                    missing.add(name);
                    replacement = "";
                } else {
                    replacement = String.valueOf(vars.get(name));
                }
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException(I18n.t("template.undefined", String.join(", ", missing)));
        }
        return sb.toString();
    }

    /** 从 classpath 读取模板文本。 */
    public static String load(ClassLoader loader, String resource) {
        try (InputStream in = loader.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalArgumentException(I18n.t("template.notFound", resource));
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(I18n.t("template.readFailed", resource), e);
        }
    }
}
