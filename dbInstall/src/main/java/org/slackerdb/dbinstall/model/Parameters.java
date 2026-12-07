package org.slackerdb.dbinstall.model;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** 数据库参数元数据（classpath 上的 {@code parameters.yaml}）。 */
public final class Parameters {

    public static final String RESOURCE = "parameters.yaml";
    private static final Set<String> TYPES = Set.of("string", "int", "bool", "size", "choice");
    private static final Set<String> MUTABILITY = Set.of("readonly", "restart", "online");

    private static volatile Parameters defaults;
    private final List<ParamDef> params;

    private Parameters(List<ParamDef> params) {
        this.params = List.copyOf(params);
    }

    /** classpath 上的 parameters.yaml（加载一次）。 */
    public static Parameters defaults() {
        Parameters p = defaults;
        if (p == null) {
            try (InputStream in = Parameters.class.getClassLoader().getResourceAsStream(RESOURCE)) {
                if (in == null) {
                    throw new IllegalStateException(RESOURCE + " not found on classpath");
                }
                p = parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            defaults = p;
        }
        return p;
    }

    /** 解析；内容不合法时抛 IllegalStateException（这是开发期错误，测试会覆盖）。 */
    public static Parameters parse(String yaml) {
        Object root = new Yaml(new SafeConstructor(new LoaderOptions())).load(yaml);
        if (!(root instanceof Map<?, ?> m) || !(m.get("parameters") instanceof List<?> list)) {
            throw new IllegalStateException(RESOURCE + ": top-level 'parameters' list is required");
        }
        List<ParamDef> out = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> p) || p.get("key") == null) {
                throw new IllegalStateException(RESOURCE + ": every entry needs a key: " + o);
            }
            String key = String.valueOf(p.get("key"));
            String type = p.get("type") == null ? "string" : String.valueOf(p.get("type"));
            String mut = p.get("mutability") == null ? "restart" : String.valueOf(p.get("mutability"));
            if (!TYPES.contains(type) || !MUTABILITY.contains(mut)) {
                throw new IllegalStateException(RESOURCE + ": bad type or mutability for " + key);
            }
            if (!key.matches("[a-z][a-z0-9_]*")) {
                throw new IllegalStateException(RESOURCE + ": bad key " + key);
            }
            out.add(new ParamDef(key, mut, type, strings(p.get("choices")),
                    p.get("min") instanceof Number n ? n.intValue() : null,
                    p.get("max") instanceof Number n ? n.intValue() : null,
                    strings(p.get("appliesTo")), Boolean.TRUE.equals(p.get("advanced"))));
        }
        return new Parameters(out);
    }

    private static List<String> strings(Object o) {
        if (!(o instanceof List<?> l)) {
            return List.of();
        }
        return l.stream().map(String::valueOf).toList();
    }

    public List<ParamDef> all() {
        return params;
    }

    public Optional<ParamDef> find(String key) {
        return params.stream().filter(p -> p.key().equals(key)).findFirst();
    }
}
