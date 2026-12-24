package org.slackerdb.installer.internal.component;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.response.FieldError;
import org.slackerdb.installer.internal.response.ValidationErrors;
import org.slackerdb.installer.internal.response.Yamls;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 组件清单（classpath 上的 {@code components.yaml}）与选择规则（F-CMP-01..05）。
 *
 * <p>选择规则：依赖自动带上、必选不能取消、被依赖的不能取消。Web 树与终端校验共用这里的实现。</p>
 */
public final class ComponentManifest {

    public static final String RESOURCE = "components.yaml";

    /** YAML 文件的根结构。 */
    public static class ComponentsFile {
        private List<ComponentDef> components = new ArrayList<>();

        public List<ComponentDef> getComponents() {
            return components;
        }

        public void setComponents(List<ComponentDef> components) {
            this.components = components;
        }
    }

    private final List<ComponentDef> roots;
    private final Map<String, ComponentDef> leaves = new LinkedHashMap<>();
    private final Map<String, List<Glob>> globs = new LinkedHashMap<>();

    private ComponentManifest(List<ComponentDef> roots) {
        this.roots = List.copyOf(roots);
        List<String> problems = new ArrayList<>();
        collect(roots, problems);
        for (ComponentDef c : leaves.values()) {
            for (String dep : c.getDependsOn()) {
                if (!leaves.containsKey(dep)) {
                    problems.add(I18n.t("component.unknownDependency", c.getId(), dep));
                }
            }
        }
        if (problems.isEmpty()) {
            for (String id : leaves.keySet()) {
                findCycle(id, new ArrayDeque<>(), new HashSet<>(), problems);
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException(I18n.t("component.invalid", String.join("\n  ", problems)));
        }
    }

    private void collect(List<ComponentDef> list, List<String> problems) {
        for (ComponentDef c : list) {
            if (c.getId() == null || c.getId().isBlank()) {
                problems.add(I18n.t("component.missingId", c.getName()));
                continue;
            }
            if (c.isGroup()) {
                if (!c.getPayload().isEmpty() || !c.getDependsOn().isEmpty() || c.isRequired()) {
                    problems.add(I18n.t("component.groupFields", c.getId()));
                }
                if (leaves.containsKey(c.getId())) {
                    problems.add(I18n.t("component.duplicateId", c.getId()));
                }
                collect(c.getChildren(), problems);
                continue;
            }
            if (leaves.put(c.getId(), c) != null) {
                problems.add(I18n.t("component.duplicateId", c.getId()));
            }
            globs.put(c.getId(), c.getPayload().stream().map(Glob::of).toList());
        }
    }

    private void findCycle(String id, Deque<String> stack, Set<String> done, List<String> problems) {
        if (done.contains(id)) {
            return;
        }
        if (stack.contains(id)) {
            problems.add(I18n.t("component.cycle", String.join(" → ", stack), id));
            return;
        }
        stack.addLast(id);
        for (String dep : leaves.get(id).getDependsOn()) {
            findCycle(dep, stack, done, problems);
        }
        stack.removeLast();
        done.add(id);
    }

    public static ComponentManifest empty() {
        return new ComponentManifest(List.of());
    }

    public static ComponentManifest parse(String yaml) {
        Map<String, Object> root = Yamls.parseMap(yaml);
        List<String> problems = new ArrayList<>();
        for (String k : root.keySet()) {
            if (!"components".equals(k)) {
                problems.add(I18n.t("component.unknownField", k));
            }
        }
        List<ComponentDef> list = parseList(root.get("components"), "components", problems);
        if (!problems.isEmpty()) {
            throw new IllegalStateException(I18n.t("component.syntax", String.join("\n  ", problems)));
        }
        return new ComponentManifest(list);
    }

    private static List<ComponentDef> parseList(Object value, String path, List<String> problems) {
        List<ComponentDef> out = new ArrayList<>();
        if (value == null) {
            return out;
        }
        if (!(value instanceof List<?> items)) {
            problems.add(I18n.t("component.expectList", path));
            return out;
        }
        for (int i = 0; i < items.size(); i++) {
            String p = path + "[" + i + "]";
            if (!(items.get(i) instanceof Map<?, ?> m)) {
                problems.add(I18n.t("component.expectMap", p));
                continue;
            }
            ComponentDef d = new ComponentDef();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                String k = String.valueOf(e.getKey());
                Object v = e.getValue();
                switch (k) {
                    case "id" -> d.setId(v == null ? null : String.valueOf(v));
                    case "name" -> d.setName(v == null ? null : String.valueOf(v));
                    case "description" -> d.setDescription(v == null ? null : String.valueOf(v));
                    case "required" -> {
                        if (v instanceof Boolean b) {
                            d.setRequired(b);
                        } else {
                            problems.add(I18n.t("component.expectBool", p, k));
                        }
                    }
                    case "internal" -> {
                        if (v instanceof Boolean b) {
                            d.setInternal(b);
                        } else {
                            problems.add(I18n.t("component.expectBool", p, k));
                        }
                    }
                    case "dependsOn" -> d.setDependsOn(strings(v, p + ".dependsOn", problems));
                    case "platforms" -> d.setPlatforms(strings(v, p + ".platforms", problems));
                    case "roles" -> d.setRoles(strings(v, p + ".roles", problems));
                    case "payload" -> d.setPayload(strings(v, p + ".payload", problems));
                    case "children" -> d.setChildren(parseList(v, p + ".children", problems));
                    default -> problems.add(I18n.t("component.unknownFieldAt", p, k));
                }
            }
            out.add(d);
        }
        return out;
    }

    private static List<String> strings(Object v, String path, List<String> problems) {
        List<String> out = new ArrayList<>();
        if (v == null) {
            return out;
        }
        if (v instanceof List<?> l) {
            l.forEach(x -> out.add(String.valueOf(x)));
        } else {
            out.add(String.valueOf(v));
        }
        return out;
    }

    /** 从 classpath 加载；没有该资源时返回空清单。 */
    public static ComponentManifest load(ClassLoader loader, String resource) {
        try (InputStream in = loader.getResourceAsStream(resource)) {
            if (in == null) {
                return empty();
            }
            return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(I18n.t("component.readFailed", resource), e);
        }
    }

    public boolean isEmpty() {
        return leaves.isEmpty();
    }

    /** 树的根节点（含分组），用于界面。 */
    public List<ComponentDef> roots() {
        return roots;
    }

    /** 所有可选择的组件（叶子，不含内部组件），按清单顺序。 */
    public List<ComponentDef> components() {
        return leaves.values().stream().filter(c -> !c.isInternal()).toList();
    }

    public Optional<ComponentDef> find(String id) {
        return Optional.ofNullable(leaves.get(id)).filter(c -> !c.isInternal());
    }

    public List<String> requiredIds(String platformId) {
        return leaves.values().stream().filter(c -> c.isRequired() && c.appliesTo(platformId))
                .map(ComponentDef::getId).toList();
    }

    /** 给定选择加上必选项和全部传递依赖（Web 勾选联动用）。 */
    public Set<String> closure(Collection<String> selected, String platformId) {
        Set<String> out = new LinkedHashSet<>(requiredIds(platformId));
        Deque<String> todo = new ArrayDeque<>(selected);
        todo.addAll(out);
        while (!todo.isEmpty()) {
            String id = todo.pop();
            ComponentDef c = leaves.get(id);
            if (c == null) {
                continue;
            }
            out.add(id);
            for (String dep : c.getDependsOn()) {
                if (!out.contains(dep)) {
                    todo.push(dep);
                }
            }
        }
        // 保持清单顺序
        List<String> ordered = new ArrayList<>();
        for (String id : leaves.keySet()) {
            if (out.contains(id)) {
                ordered.add(id);
            }
        }
        return new LinkedHashSet<>(ordered);
    }

    /**
     * 不能取消勾选的原因；可以取消时返回 null。
     */
    public String deselectBlocker(String id, Collection<String> selected) {
        ComponentDef c = leaves.get(id);
        if (c == null) {
            return null;
        }
        if (c.isRequired()) {
            return I18n.t("component.isRequired", c.label());
        }
        for (String other : selected) {
            ComponentDef o = leaves.get(other);
            if (o != null && !other.equals(id) && o.getDependsOn().contains(id)) {
                return I18n.t("component.dependsOn", o.label(), c.label());
            }
        }
        return null;
    }

    /** 响应文件中组件选择的校验（字段路径 {@code deployment.components}）。 */
    public List<FieldError> validateSelection(List<String> selected, String platformId) {
        List<FieldError> errors = new ArrayList<>();
        if (selected == null || isEmpty()) {
            return errors;
        }
        String path = "deployment.components";
        Set<String> sel = new HashSet<>(selected);
        for (int i = 0; i < selected.size(); i++) {
            String id = selected.get(i);
            ComponentDef c = leaves.get(id);
            if (c == null) {
                errors.add(new FieldError(path + "[" + i + "]", I18n.t("component.unknown", id), FieldError.Kind.FORMAT));
            } else if (!c.appliesTo(platformId)) {
                errors.add(new FieldError(path + "[" + i + "]", I18n.t("component.notForPlatform", id, platformId),
                        FieldError.Kind.FORMAT));
            } else {
                for (String dep : c.getDependsOn()) {
                    if (!sel.contains(dep)) {
                        errors.add(new FieldError(path, I18n.t("component.selectDependency", id, dep),
                                FieldError.Kind.MISSING));
                    }
                }
            }
        }
        for (String req : requiredIds(platformId)) {
            if (!sel.contains(req)) {
                errors.add(new FieldError(path, I18n.t("component.missingRequired", req), FieldError.Kind.MISSING));
            }
        }
        return errors;
    }

    /** 文件归属的组件；不属于任何组件（公共文件，始终安装）时为空。 */
    public Optional<String> ownerOf(String relativePath) {
        for (Map.Entry<String, List<Glob>> e : globs.entrySet()) {
            for (Glob g : e.getValue()) {
                if (g.matches(relativePath)) {
                    return Optional.of(e.getKey());
                }
            }
        }
        return Optional.empty();
    }

    /**
     * 某个节点实际安装的组件（F-CMP-05）：声明了 {@code roles} 的组件只装到具有其中某个角色的节点上，
     * 没有声明 roles 的组件装到所有节点。
     *
     * @param selected  响应文件选择的组件
     * @param nodeRoles 节点的角色（没有声明时为空）
     */
    public List<String> forNode(Collection<String> selected, Collection<String> nodeRoles) {
        List<String> out = new ArrayList<>();
        for (String id : selected) {
            ComponentDef c = leaves.get(id);
            if (c == null || c.getRoles().isEmpty() || c.getRoles().stream().anyMatch(nodeRoles::contains)) {
                out.add(id);
            }
        }
        return out;
    }

    /** 同时属于多个组件的文件（清单错误：一个文件只能属于一个组件）。 */
    public Map<String, List<String>> overlaps(Collection<String> paths) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (String p : paths) {
            List<String> owners = new ArrayList<>();
            for (Map.Entry<String, List<Glob>> e : globs.entrySet()) {
                if (e.getValue().stream().anyMatch(g -> g.matches(p))) {
                    owners.add(e.getKey());
                }
            }
            if (owners.size() > 1) {
                out.put(p, owners);
            }
        }
        return out;
    }

    /** 属于未选组件、安装时要裁剪掉的文件。 */
    public List<String> filesToPrune(Collection<String> paths, Collection<String> selected) {
        Set<String> sel = new HashSet<>(selected);
        List<String> out = new ArrayList<>();
        for (String p : paths) {
            Optional<String> owner = ownerOf(p);
            if (owner.isPresent() && !sel.contains(owner.get())) {
                out.add(p);
            }
        }
        return out;
    }

    /** 所选组件（加公共文件）的总字节数。 */
    public long sizeOf(Collection<String> selected, Map<String, Long> fileSizes) {
        Set<String> sel = new HashSet<>(selected);
        long total = 0;
        for (Map.Entry<String, Long> e : fileSizes.entrySet()) {
            Optional<String> owner = ownerOf(e.getKey());
            if (owner.isEmpty() || sel.contains(owner.get())) {
                total += e.getValue();
            }
        }
        return total;
    }

    /** 单个组件的字节数。 */
    public long sizeOfComponent(String id, Map<String, Long> fileSizes) {
        long total = 0;
        for (Map.Entry<String, Long> e : fileSizes.entrySet()) {
            if (ownerOf(e.getKey()).filter(id::equals).isPresent()) {
                total += e.getValue();
            }
        }
        return total;
    }
}
