package org.slackerdb.dbinstall.pages;

import org.slackerdb.dbinstall.model.Instance;
import org.slackerdb.dbinstall.model.Inventory;
import org.slackerdb.installer.Host;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 页面里读取各节点现状的小工具（只读）。 */
final class Nodes {

    private Nodes() {
    }

    /** 每个节点上的实例（节点名 → 清单），按 hosts 的顺序。 */
    static Map<String, Inventory> inventories(List<Host> hosts, String dir) {
        Map<String, Inventory> out = new LinkedHashMap<>();
        for (Host h : hosts) {
            out.put(h.name(), Inventory.read(h, dir));
        }
        return out;
    }

    /** 第一个有这个实例的节点上的定义；都没有时为 null。 */
    static Instance find(Map<String, Inventory> inv, String db) {
        return inv.values().stream().map(i -> i.get(db)).filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    static Host host(List<Host> hosts, String name) {
        return hosts.stream().filter(h -> h.name().equals(name)).findFirst().orElse(null);
    }
}
