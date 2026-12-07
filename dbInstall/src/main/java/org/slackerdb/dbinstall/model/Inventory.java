package org.slackerdb.dbinstall.model;

import org.slackerdb.installer.ActionContext;
import org.slackerdb.installer.Host;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 一个节点上已有的数据库实例：读取 {@code databases/*}/instance.yaml}。没有 Inventory 文件（D6）：
 * 节点上的 databases/ 目录就是该节点自己的配置。
 */
public final class Inventory {

    private final Map<String, Instance> instances;
    private final List<String> problems;

    private Inventory(Map<String, Instance> instances, List<String> problems) {
        this.instances = instances;
        this.problems = problems;
    }

    /** 页面中读取（只读）。 */
    public static Inventory read(Host host, String installDir) {
        NodeLayout l = new NodeLayout(installDir, host.isWindows());
        return read(l, host::list, host::exists, host::readText);
    }

    /** 安装动作中读取当前节点。 */
    public static Inventory read(ActionContext ctx) {
        NodeLayout l = new NodeLayout(ctx.installDir(), ctx.isWindows());
        return read(l, ctx::list, ctx::exists, ctx::readText);
    }

    static Inventory read(NodeLayout l, Function<String, List<String>> list, Predicate<String> exists,
                          Function<String, String> readText) {
        Map<String, Instance> out = new TreeMap<>();
        List<String> problems = new ArrayList<>();
        for (String d : list.apply(l.databasesDir())) {
            if (d.startsWith(".")) {
                continue;
            }
            String f = l.instanceFile(d);
            if (!exists.test(f)) {
                continue;
            }
            try {
                Instance i = Instance.parse(readText.apply(f));
                out.put(i.name(), i);
            } catch (RuntimeException e) {
                problems.add(f + ": " + e.getMessage());
            }
        }
        return new Inventory(out, problems);
    }

    public Map<String, Instance> instances() {
        return instances;
    }

    public Instance get(String name) {
        return instances.get(name);
    }

    public boolean has(String name) {
        return instances.containsKey(name);
    }

    /** 读取失败的 instance.yaml（文件损坏等），显示给用户。 */
    public List<String> problems() {
        return problems;
    }
}
