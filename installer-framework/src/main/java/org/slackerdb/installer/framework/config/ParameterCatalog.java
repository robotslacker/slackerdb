package org.slackerdb.installer.framework.config;

import org.slackerdb.installer.framework.response.ValidationErrors;
import org.slackerdb.installer.framework.response.YamlBinder;
import org.slackerdb.installer.framework.response.Yamls;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 参数目录（F-CFG-03/04）：classpath 上的 {@code parameters.yaml}，形如
 * <pre>
 * parameters:
 *   - key: memory_limit
 *     type: size
 *     mutability: restart
 * </pre>
 * Web 的参数表和终端校验都依据它。
 */
public final class ParameterCatalog {

    public static final String RESOURCE = "parameters.yaml";

    public static class ParametersFile {
        private List<ParameterDef> parameters = new ArrayList<>();

        public List<ParameterDef> getParameters() {
            return parameters;
        }

        public void setParameters(List<ParameterDef> parameters) {
            this.parameters = parameters;
        }
    }

    private final Map<String, ParameterDef> byKey = new LinkedHashMap<>();

    private ParameterCatalog(List<ParameterDef> defs) {
        for (ParameterDef d : defs) {
            if (d.getKey() == null || d.getKey().isBlank()) {
                throw new IllegalStateException("参数目录有误：存在没有 key 的参数");
            }
            if (byKey.put(d.getKey(), d) != null) {
                throw new IllegalStateException("参数目录有误：参数重复 " + d.getKey());
            }
            if (d.getType() == ParameterDef.Type.ENUM && (d.getValues() == null || d.getValues().isEmpty())) {
                throw new IllegalStateException("参数目录有误：枚举参数 " + d.getKey() + " 缺少 values");
            }
        }
    }

    public static ParameterCatalog empty() {
        return new ParameterCatalog(List.of());
    }

    public static ParameterCatalog parse(String yaml) {
        ValidationErrors errors = new ValidationErrors();
        ParametersFile f = YamlBinder.bind(Yamls.parseMap(yaml), ParametersFile.class, errors);
        if (!errors.isEmpty()) {
            throw new IllegalStateException("参数目录格式错误：\n" + errors.render("  "));
        }
        return new ParameterCatalog(f.getParameters());
    }

    public static ParameterCatalog load(ClassLoader loader, String resource) {
        try (InputStream in = loader.getResourceAsStream(resource)) {
            if (in == null) {
                return empty();
            }
            return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("读取 " + resource + " 失败", e);
        }
    }

    public List<ParameterDef> all() {
        return List.copyOf(byKey.values());
    }

    public List<ParameterDef> applicableTo(String tag) {
        return byKey.values().stream().filter(d -> d.appliesTo(tag)).toList();
    }

    public Optional<ParameterDef> find(String key) {
        return Optional.ofNullable(byKey.get(key));
    }

    public boolean isEmpty() {
        return byKey.isEmpty();
    }

    /**
     * 校验一组参数修改。
     *
     * @param values     键 → 新值
     * @param pathPrefix 错误路径前缀，如 {@code database.server.params}
     * @param allowReadonly 是否允许设置只读参数（创建时允许，修改时不允许）
     */
    public ValidationErrors validate(Map<String, String> values, String pathPrefix, boolean allowReadonly) {
        ValidationErrors errors = new ValidationErrors();
        for (Map.Entry<String, String> e : values.entrySet()) {
            String path = pathPrefix == null || pathPrefix.isEmpty() ? e.getKey() : pathPrefix + "." + e.getKey();
            ParameterDef d = byKey.get(e.getKey());
            if (d == null) {
                errors.add(path, "未知参数");
                continue;
            }
            if (!allowReadonly && d.getMutability() == ParameterDef.Mutability.READONLY) {
                errors.add(path, "只读参数，不能修改");
                continue;
            }
            String problem = d.validate(e.getValue());
            if (problem != null) {
                errors.add(path, problem);
            }
        }
        return errors;
    }
}
