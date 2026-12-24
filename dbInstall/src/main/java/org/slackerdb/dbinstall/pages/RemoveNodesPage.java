package org.slackerdb.dbinstall.pages;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.model.Instance;
import org.slackerdb.dbinstall.model.Inventory;
import org.slackerdb.dbinstall.model.SiloSettings;
import org.slackerdb.installer.FormPage;
import org.slackerdb.installer.Result;

import java.util.List;
import java.util.Map;

/**
 * removeNodes（设计 5.3）：注销被移除节点上的全部服务并删除其安装目录。
 * 规则：至少保留一个节点；被移除节点上不能有单节点类型的库（它们的数据只在那台机器上）；
 * 每个 cluster-lake 库至少还留在一个节点上。
 */
public class RemoveNodesPage extends FormPage {

    @Override
    public void init() {
        setTitle(msg("page.removeNodes.title"));
        setMessage(msg("page.removeNodes.message"));
        addListField(Keys.REMOVE_NODES, msg("page.removeNodes.nodes")).required();
    }

    @Override
    public boolean isVisible() {
        return OperationPage.op(this::getString) == Operation.REMOVE_NODES;
    }

    @Override
    public Result validate() {
        List<String> nodes = getNodes();
        List<String> remove = getList(Keys.REMOVE_NODES);
        for (String n : remove) {
            if (!nodes.contains(n)) {
                return Result.error(Keys.REMOVE_NODES, msg("page.removeNodes.unknown", n));
            }
        }
        List<String> keep = nodes.stream().filter(n -> !remove.contains(n)).toList();
        if (keep.isEmpty()) {
            return Result.error(Keys.REMOVE_NODES, msg("page.removeNodes.keepOne"));
        }
        SiloSettings silo = isCluster() ? SiloSettings.fromVars(this::getString, this::getNodeDirs) : null;
        for (String n : remove) {
            if (silo != null && silo.runsOn(n)) {
                return Result.error(Keys.REMOVE_NODES, msg("page.removeNodes.silo", n));
            }
        }
        Map<String, Inventory> inv;
        try {
            inv = Nodes.inventories(hosts());
        } catch (RuntimeException e) {
            return Result.error(Keys.NODES, e.getMessage());
        }
        for (String n : remove) {
            Inventory i = inv.get(n);
            if (i == null) {
                continue;
            }
            for (Instance db : i.instances().values()) {
                if (db.type().isSingleNode()) {
                    return Result.error(Keys.REMOVE_NODES, msg("page.removeNodes.singleNode", n, db.name()));
                }
                boolean elsewhere = keep.stream().anyMatch(k -> inv.get(k) != null && inv.get(k).has(db.name()));
                if (!elsewhere) {
                    return Result.error(Keys.REMOVE_NODES, msg("page.removeNodes.lastCopy", db.name(), n));
                }
            }
        }
        return Result.ok();
    }

    @Override
    public boolean onNext() {
        return confirm(msg("page.removeNodes.confirm", String.join(", ", getList(Keys.REMOVE_NODES))));
    }
}
