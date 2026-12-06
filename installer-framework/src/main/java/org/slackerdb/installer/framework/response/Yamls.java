package org.slackerdb.installer.framework.response;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.representer.Representer;
import org.yaml.snakeyaml.resolver.Resolver;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * YAML 解析：只认 {@code true/false} 为布尔值（不把 yes/no/on/off 当布尔），不解析时间戳，禁止重复键。
 */
public final class Yamls {

    private Yamls() {
    }

    static final class StrictResolver extends Resolver {
        @Override
        protected void addImplicitResolvers() {
            addImplicitResolver(Tag.BOOL, Pattern.compile("^(?:true|True|TRUE|false|False|FALSE)$"), "tTfF");
            addImplicitResolver(Tag.INT, Pattern.compile("^[-+]?(?:0|[1-9][0-9]*)$"), "-+0123456789");
            addImplicitResolver(Tag.FLOAT,
                    Pattern.compile("^[-+]?(?:[0-9]+\\.[0-9]*(?:[eE][-+]?[0-9]+)?|\\.[0-9]+)$"), "-+0123456789.");
            addImplicitResolver(Tag.NULL, Pattern.compile("^(?:~|null|Null|NULL)$"), "~nN");
            addImplicitResolver(Tag.NULL, Pattern.compile("^$"), null);
        }
    }

    public static Yaml newYaml() {
        LoaderOptions lo = new LoaderOptions();
        lo.setAllowDuplicateKeys(false);
        DumperOptions dumper = new DumperOptions();
        return new Yaml(new SafeConstructor(lo), new Representer(dumper), dumper, lo, new StrictResolver());
    }

    /**
     * 解析为 Map；空文档返回空 Map。
     *
     * @throws IllegalArgumentException 语法错误或根不是映射；消息带行号
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseMap(String text) {
        Object root;
        try {
            root = newYaml().load(text);
        } catch (MarkedYAMLException e) {
            var mark = e.getProblemMark();
            String where = mark == null ? "" : "第 " + (mark.getLine() + 1) + " 行第 " + (mark.getColumn() + 1) + " 列：";
            throw new IllegalArgumentException("YAML 格式错误，" + where + e.getProblem(), e);
        } catch (YAMLException e) {
            throw new IllegalArgumentException("YAML 格式错误：" + e.getMessage(), e);
        }
        if (root == null) {
            return new LinkedHashMap<>();
        }
        if (!(root instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("YAML 格式错误：顶层必须是键值映射");
        }
        return (Map<String, Object>) root;
    }
}
