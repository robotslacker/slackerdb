package org.slackerdb.installer.internal.flow;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.Field;
import org.slackerdb.installer.Node;
import org.slackerdb.installer.NodeDirs;
import org.slackerdb.installer.Variables;
import org.slackerdb.installer.internal.config.Sizes;
import org.slackerdb.installer.internal.response.EnvRefs;
import org.slackerdb.installer.internal.response.FieldError;
import org.slackerdb.installer.internal.response.ValidationErrors;
import org.slackerdb.installer.internal.target.TargetPaths;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 安装变量表的实现：变量声明（来自各页面的字段）、取值、校验、与响应文件互转。
 *
 * <p>值按字段类型规范化保存：整数为 Integer，布尔为 Boolean，列表为 List&lt;String&gt;，节点列表为 List&lt;Node&gt;，其余为 String。
 * 格式不对的输入原样保存为 String，校验时报 FORMAT。</p>
 */
public final class VariableStore implements Variables {

    private final Map<String, Object> values = new LinkedHashMap<>();
    private final Map<String, Field> defs = new LinkedHashMap<>();
    private final Map<String, String> owners = new LinkedHashMap<>();
    private final Set<String> prefixes = new LinkedHashSet<>();
    private final Function<String, String> env;
    private Runnable onChange = () -> {
    };

    public VariableStore(Function<String, String> env) {
        this.env = env;
    }

    void onChange(Runnable r) {
        this.onChange = r;
    }

    // ------------------------------------------------------------------ 声明

    /** 声明一个变量。同一个 key 被两个页面声明时报错（防止页面之间悄悄互相覆盖）。 */
    public synchronized void declare(Field f, String owner) {
        if (!f.isValue()) {
            return;
        }
        Field old = defs.get(f.getKey());
        if (old != null && !owners.get(f.getKey()).equals(owner)) {
            throw new IllegalStateException(I18n.t("vars.duplicate", f.getKey(), owners.get(f.getKey()), owner));
        }
        defs.put(f.getKey(), f);
        owners.put(f.getKey(), owner);
    }

    /** 声明一组动态 key（如 {@code install.roles.}、{@code checks.override.}）。 */
    public synchronized void declarePrefix(String prefix) {
        prefixes.add(prefix);
    }

    public synchronized boolean isPrefix(String prefix) {
        return prefixes.contains(prefix);
    }

    public synchronized Field def(String key) {
        return defs.get(key);
    }

    public synchronized Collection<Field> defs() {
        return List.copyOf(defs.values());
    }

    public synchronized String owner(String key) {
        return owners.get(key);
    }

    public synchronized boolean isKnown(String key) {
        if (defs.containsKey(key)) {
            return true;
        }
        for (String p : prefixes) {
            if (key.startsWith(p) && key.length() > p.length()) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ 取值

    /** 有效值：填写值，否则默认值；不解析 {@code ${env:}}。 */
    public synchronized Object raw(String key) {
        if (values.containsKey(key)) {
            return values.get(key);
        }
        Field f = defs.get(key);
        return f == null ? null : f.getDefaultValue();
    }

    /** 只看填写值。 */
    public synchronized Object explicit(String key) {
        return values.get(key);
    }

    @Override
    public synchronized boolean isSet(String key) {
        return values.containsKey(key);
    }

    @Override
    public String getString(String key) {
        Object v = raw(key);
        if (v == null) {
            return null;
        }
        if (v instanceof List<?> l) {
            return String.join(",", l.stream().map(String::valueOf).toList());
        }
        return resolve(String.valueOf(v));
    }

    /** 展开 {@code ${env:NAME}}；变量没有定义时为 null。 */
    public String resolve(String s) {
        return EnvRefs.isRef(s) ? EnvRefs.varName(s).map(env).orElse(null) : s;
    }

    @Override
    public List<Node> getNodeList(String key) {
        return raw(key) instanceof Collection<?> c ? nodes(c) : List.of();
    }

    @Override
    public List<NodeDirs> getNodeDirs(String key) {
        return raw(key) instanceof Collection<?> c ? nodeDirs(c) : List.of();
    }

    private static List<NodeDirs> nodeDirs(Collection<?> c) {
        return c.stream().map(NodeDirs::parse).filter(java.util.Objects::nonNull).toList();
    }

    private static List<Node> nodes(Collection<?> c) {
        return c.stream().map(Node::parse).filter(java.util.Objects::nonNull).toList();
    }

    @Override
    public Integer getInt(String key) {
        Object v = raw(key);
        if (v instanceof Integer i) {
            return i;
        }
        if (v instanceof Number n) {
            return n.intValue();
        }
        String s = getString(key);
        if (s == null) {
            return null;
        }
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @Override
    public boolean getBool(String key) {
        Object v = raw(key);
        if (v instanceof Boolean b) {
            return b;
        }
        return v != null && "true".equalsIgnoreCase(String.valueOf(v).trim());
    }

    @Override
    public List<String> getList(String key) {
        Object v = raw(key);
        if (v == null) {
            return List.of();
        }
        if (v instanceof List<?> l) {
            return l.stream().map(String::valueOf).toList();
        }
        return splitList(String.valueOf(v));
    }

    @Override
    public synchronized Map<String, Object> getMap(String prefix) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : values.entrySet()) {
            if (e.getKey().startsWith(prefix)) {
                out.put(e.getKey().substring(prefix.length()), e.getValue());
            }
        }
        return out;
    }

    @Override
    public void set(String key, Object value) {
        synchronized (this) {
            Object v = normalize(key, value);
            if (v == null) {
                values.remove(key);
            } else {
                values.put(key, v);
            }
        }
        onChange.run();
    }

    /** 删除以某前缀开头的全部值。 */
    public void clearPrefix(String prefix) {
        synchronized (this) {
            values.keySet().removeIf(k -> k.startsWith(prefix));
        }
        onChange.run();
    }

    public synchronized Map<String, Object> snapshot() {
        return new LinkedHashMap<>(values);
    }

    public Function<String, String> env() {
        return env;
    }

    private Object normalize(String key, Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof String s) {
            s = s.strip();
            if (s.isEmpty()) {
                return null;
            }
            value = s;
        }
        Field f = defs.get(key);
        if (f == null) {
            return value;
        }
        switch (f.getType()) {
            case INTEGER, PORT -> {
                if (value instanceof Number n) {
                    return n.intValue();
                }
                if (EnvRefs.isRef(String.valueOf(value))) {
                    return value;
                }
                try {
                    return Integer.parseInt(String.valueOf(value).trim());
                } catch (NumberFormatException e) {
                    return String.valueOf(value);
                }
            }
            case BOOLEAN -> {
                if (value instanceof Boolean b) {
                    return b;
                }
                String s = String.valueOf(value).trim();
                if (s.equalsIgnoreCase("true")) {
                    return Boolean.TRUE;
                }
                if (s.equalsIgnoreCase("false")) {
                    return Boolean.FALSE;
                }
                return s;
            }
            case LIST -> {
                if (value instanceof Collection<?> c) {
                    List<String> l = new ArrayList<>();
                    c.forEach(x -> {
                        if (x != null && !String.valueOf(x).isBlank()) {
                            l.add(String.valueOf(x).strip());
                        }
                    });
                    return l.isEmpty() ? null : l;
                }
                List<String> l = splitList(String.valueOf(value));
                return l.isEmpty() ? null : l;
            }
            case NODES -> {
                List<Node> l = nodes(value instanceof Collection<?> c ? c
                        : value instanceof Map<?, ?> ? List.of(value) : splitList(String.valueOf(value)));
                return l.isEmpty() ? null : l;
            }
            case NODE_DIRS -> {
                List<NodeDirs> l = nodeDirs(value instanceof Collection<?> c ? c
                        : value instanceof Map<?, ?> ? List.of(value) : splitList(String.valueOf(value)));
                // 空列表要保留：缺省是全部节点，用户可能全部取消了
                return l;
            }
            case CHOICE -> {
                return f.canonical(String.valueOf(value));
            }
            default -> {
                return value instanceof Collection<?> || value instanceof Map<?, ?> ? value : String.valueOf(value);
            }
        }
    }

    static List<String> splitList(String s) {
        List<String> out = new ArrayList<>();
        for (String part : s.split("[,;\\s]+")) {
            if (!part.isBlank()) {
                out.add(part.strip());
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ 校验

    /** 校验一个字段：缺值（MISSING）或格式错误（FORMAT）；通过返回 null。 */
    public FieldError validate(Field f) {
        if (!f.isValue()) {
            return null;
        }
        Object v = raw(f.getKey());
        String key = f.getKey();
        if (v == null || (v instanceof String s && s.isBlank())) {
            return f.isRequired() ? new FieldError(key, I18n.t("vars.missing", f.getLabel()), FieldError.Kind.MISSING) : null;
        }
        if (v instanceof String s && EnvRefs.isRef(s)) {
            String name = EnvRefs.varName(s).orElseThrow();
            return env.apply(name) == null
                    ? new FieldError(key, I18n.t("vars.envUndefined", name), FieldError.Kind.MISSING) : null;
        }
        switch (f.getType()) {
            case INTEGER, PORT -> {
                if (!(v instanceof Integer i)) {
                    return new FieldError(key, I18n.t("vars.notInteger", f.getLabel(), v), FieldError.Kind.FORMAT);
                }
                if ((f.getMin() != null && i < f.getMin()) || (f.getMax() != null && i > f.getMax())) {
                    return new FieldError(key, I18n.t("vars.outOfRange", f.getLabel(), f.getMin(), f.getMax()),
                            FieldError.Kind.FORMAT);
                }
            }
            case BOOLEAN -> {
                if (!(v instanceof Boolean)) {
                    return new FieldError(key, I18n.t("vars.notBoolean", f.getLabel(), v), FieldError.Kind.FORMAT);
                }
            }
            case CHOICE -> {
                if (!f.getChoices().isEmpty() && !f.getChoices().containsKey(String.valueOf(v))) {
                    return new FieldError(key, I18n.t("vars.notChoice", f.getLabel(), String.join(" / ", f.getChoices().keySet()), v), FieldError.Kind.FORMAT);
                }
                String why = f.unavailableReason(String.valueOf(v));
                if (why != null) {
                    return new FieldError(key, I18n.t("common.kv", f.getChoices().getOrDefault(String.valueOf(v), String.valueOf(v)), why),
                            FieldError.Kind.FORMAT);
                }
            }
            case DIRECTORY -> {
                if (!TargetPaths.isAbsolute(String.valueOf(v))) {
                    return new FieldError(key, I18n.t("vars.notAbsolute", f.getLabel(), v), FieldError.Kind.FORMAT);
                }
            }
            case SIZE -> {
                if (Sizes.parse(String.valueOf(v)) < 0) {
                    return new FieldError(key, I18n.t("vars.badSize", f.getLabel(), v), FieldError.Kind.FORMAT);
                }
            }
            case LIST -> {
                if (f.isRequired() && getList(key).isEmpty()) {
                    return new FieldError(key, I18n.t("vars.missing", f.getLabel()), FieldError.Kind.MISSING);
                }
            }
            case NODES -> {
                for (Node n : getNodeList(key)) {
                    for (String s : new String[] {n.user(), n.password(), n.keyFile(), n.keyPassphrase(), n.dir()}) {
                        if (s != null && resolve(s) == null) {
                            return new FieldError(key, n.host() + ": " + I18n.t("vars.envUndefined", EnvRefs.varName(s).orElseThrow()),
                                    FieldError.Kind.MISSING);
                        }
                    }
                    if (n.dir() != null && !TargetPaths.isAbsolute(resolve(n.dir()))) {
                        return new FieldError(key, n.host() + ": " + I18n.t("vars.notAbsolute", I18n.t("page.target.dir"), n.dir()),
                                FieldError.Kind.FORMAT);
                    }
                }
            }
            case NODE_DIRS -> {
                return validateNodeDirs(f, getNodeDirs(key));
            }
            default -> {
                // 文本类不检查格式
            }
        }
        return null;
    }

    private static FieldError validateNodeDirs(Field f, List<NodeDirs> list) {
        if (list.isEmpty()) {
            return f.isRequired() ? new FieldError(f.getKey(), I18n.t("nodeDirs.none", f.getLabel()), FieldError.Kind.MISSING) : null;
        }
        Set<String> hosts = new LinkedHashSet<>();
        List<String> empty = new ArrayList<>();
        for (NodeDirs n : list) {
            if (!hosts.add(n.host())) {
                return new FieldError(f.getKey(), I18n.t("web.node.duplicate", n.host()), FieldError.Kind.FORMAT);
            }
            if (n.dirs().isEmpty()) {
                empty.add(n.host());
            }
            Set<String> seen = new LinkedHashSet<>();
            for (String d : n.dirs()) {
                if (!TargetPaths.isAbsolute(d)) {
                    return new FieldError(f.getKey(), n.host() + ": " + I18n.t("vars.notAbsolute", I18n.t("nodeDirs.dirs"), d),
                            FieldError.Kind.FORMAT);
                }
                if (!seen.add(TargetPaths.normalize(d))) {
                    return new FieldError(f.getKey(), I18n.t("nodeDirs.duplicateDir", n.host(), d), FieldError.Kind.FORMAT);
                }
            }
        }
        return empty.isEmpty() ? null
                : new FieldError(f.getKey(), I18n.t("nodeDirs.noDirs", String.join(", ", empty)), FieldError.Kind.MISSING);
    }

    // ------------------------------------------------------------------ 响应文件

    /** 把解析后的 YAML 树并入变量表；返回不认识的 key（UNKNOWN）。 */
    public ValidationErrors load(Map<String, Object> tree, Set<String> reserved) {
        ValidationErrors errors = new ValidationErrors();
        Map<String, Object> flat = new LinkedHashMap<>();
        flatten("", tree, flat);
        for (Map.Entry<String, Object> e : flat.entrySet()) {
            String k = e.getKey();
            if (reserved.contains(k)) {
                continue;
            }
            if (!isKnown(k)) {
                errors.add(k, I18n.t("vars.unknownKey"), FieldError.Kind.UNKNOWN);
                continue;
            }
            Field f = def(k);
            if (f != null && f.getType() == Field.Type.NODES && e.getValue() instanceof Collection<?> items) {
                int i = 0;
                for (Object item : items) {
                    for (String problem : Node.problems(item)) {
                        errors.add(k + "[" + i + "]", problem, FieldError.Kind.FORMAT);
                    }
                    i++;
                }
            }
            if (f != null && f.getType() == Field.Type.NODE_DIRS && e.getValue() instanceof Collection<?> items) {
                for (Object item : items) {
                    NodeDirs.problems(item).forEach(p -> errors.add(k, p, FieldError.Kind.FORMAT));
                }
            }
            set(k, e.getValue());
        }
        return errors;
    }

    private void flatten(String prefix, Map<?, ?> map, Map<String, Object> out) {
        for (Map.Entry<?, ?> e : map.entrySet()) {
            String k = prefix.isEmpty() ? String.valueOf(e.getKey()) : prefix + "." + e.getKey();
            Object v = e.getValue();
            if (v instanceof Map<?, ?> m && !defs.containsKey(k) && !m.isEmpty()) {
                // 前缀声明（如 checks.override.）下的整段保持原 key 结构
                String asPrefix = k + ".";
                if (prefixes.contains(asPrefix)) {
                    for (Map.Entry<?, ?> pe : m.entrySet()) {
                        out.put(asPrefix + pe.getKey(), pe.getValue());
                    }
                } else {
                    flatten(k, m, out);
                }
            } else {
                out.put(k, v);
            }
        }
    }
}
