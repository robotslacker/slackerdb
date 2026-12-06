package org.slackerdb.installer.framework.component;

import org.slackerdb.installer.framework.response.FieldError;
import org.slackerdb.installer.framework.response.ValidationErrors;
import org.slackerdb.installer.framework.response.YamlBinder;
import org.slackerdb.installer.framework.response.Yamls;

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
                    problems.add("组件 " + c.getId() + " 依赖了不存在的组件 " + dep);
                }
            }
        }
        if (problems.isEmpty()) {
            for (String id : leaves.keySet()) {
                findCycle(id, new ArrayDeque<>(), new HashSet<>(), problems);
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException("组件清单有误：\n  " + String.join("\n  ", problems));
        }
    }

    private void collect(List<ComponentDef> list, List<String> problems) {
        for (ComponentDef c : list) {
            if (c.getId() == null || c.getId().isBlank()) {
                problems.add("组件缺少 id：" + c.getName());
                continue;
            }
            if (c.isGroup()) {
                if (!c.getPayload().isEmpty() || !c.getDependsOn().isEmpty() || c.isRequired()) {
                    problems.add("分组 " + c.getId() + " 不能带 payload / dependsOn / required");
                }
                if (leaves.containsKey(c.getId())) {
                    problems.add("组件 id 重复：" + c.getId());
                }
                collect(c.getChildren(), problems);
                continue;
            }
            if (leaves.put(c.getId(), c) != null) {
                problems.add("组件 id 重复：" + c.getId());
            }
            globs.put(c.getId(), c.getPayload().stream().map(Glob::of).toList());
        }
    }

    private void findCycle(String id, Deque<String> stack, Set<String> done, List<String> problems) {
        if (done.contains(id)) {
            return;
        }
        if (stack.contains(id)) {
            problems.add("组件依赖成环：" + String.join(" → ", stack) + " → " + id);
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
        ValidationErrors errors = new ValidationErrors();
        ComponentsFile file = YamlBinder.bind(Yamls.parseMap(yaml), ComponentsFile.class, errors);
        if (!errors.isEmpty()) {
            throw new IllegalStateException("组件清单格式错误：\n" + errors.render("  "));
        }
        return new ComponentManifest(file.getComponents());
    }

    /** 从 classpath 加载；没有该资源时返回空清单。 */
    public static ComponentManifest load(ClassLoader loader, String resource) {
        try (InputStream in = loader.getResourceAsStream(resource)) {
            if (in == null) {
                return empty();
            }
            return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("读取 " + resource + " 失败", e);
        }
    }

    public boolean isEmpty() {
        return leaves.isEmpty();
    }

    /** 树的根节点（含分组），用于界面。 */
    public List<ComponentDef> roots() {
        return roots;
    }

    /** 所有可选择的组件（叶子），按清单顺序。 */
    public List<ComponentDef> components() {
        return List.copyOf(leaves.values());
    }

    public Optional<ComponentDef> find(String id) {
        return Optional.ofNullable(leaves.get(id));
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
            return c.label() + " 是必选组件";
        }
        for (String other : selected) {
            ComponentDef o = leaves.get(other);
            if (o != null && !other.equals(id) && o.getDependsOn().contains(id)) {
                return o.label() + " 依赖 " + c.label();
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
                errors.add(new FieldError(path + "[" + i + "]", "未知组件 " + id, FieldError.Kind.FORMAT));
            } else if (!c.appliesTo(platformId)) {
                errors.add(new FieldError(path + "[" + i + "]", "组件 " + id + " 不适用于平台 " + platformId,
                        FieldError.Kind.FORMAT));
            } else {
                for (String dep : c.getDependsOn()) {
                    if (!sel.contains(dep)) {
                        errors.add(new FieldError(path, "组件 " + id + " 依赖 " + dep + "，请一并选择",
                                FieldError.Kind.MISSING));
                    }
                }
            }
        }
        for (String req : requiredIds(platformId)) {
            if (!sel.contains(req)) {
                errors.add(new FieldError(path, "缺少必选组件 " + req, FieldError.Kind.MISSING));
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
