package org.slackerdb.dbinstall.pages;

import org.slackerdb.dbinstall.DbType;
import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.actions.ReplicateDatabasesAction;
import org.slackerdb.dbinstall.model.Instance;
import org.slackerdb.dbinstall.model.Inventory;
import org.slackerdb.installer.FormPage;
import org.slackerdb.installer.Host;
import org.slackerdb.installer.Result;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * addNodes（设计 5.2）：在新节点上安装程序，并复建参考节点上的全部 cluster-lake 数据库。
 * {@code install.nodes} 写的是已有节点；通过校验后它变成“已有 + 新增”，执行成功后的响应文件就是新的部署。
 */
public class AddNodesPage extends FormPage {

    @Override
    public void init() {
        setTitle(msg("page.addNodes.title"));
        setMessage(msg("page.addNodes.message"));
        addListField(Keys.ADD_NODES, msg("page.addNodes.nodes")).required().help(msg("page.addNodes.nodes.help"));
        addTextField(Keys.REFERENCE_NODE, msg("page.addNodes.reference")).optional()
                .help(msg("page.addNodes.reference.help"));
    }

    @Override
    public boolean isVisible() {
        return OperationPage.op(this::getString) == Operation.ADD_NODES;
    }

    /** 已有节点：第一次通过校验时记下（之后 install.nodes 已经合并了新节点）。 */
    private List<String> baseNodes() {
        List<String> base = getList(Keys.INTERNAL_BASE_NODES);
        if (base != null && !base.isEmpty()) {
            return base;
        }
        List<String> add = getList(Keys.ADD_NODES);
        return getList(Keys.NODES).stream().filter(n -> !add.contains(n)).toList();
    }

    @Override
    public Result validate() {
        if (!isCluster()) {
            return Result.error(Keys.ADD_NODES, msg("page.addNodes.needCluster"));
        }
        List<String> add = getList(Keys.ADD_NODES);
        if (add.size() != add.stream().distinct().count()) {
            return Result.error(Keys.ADD_NODES, msg("page.addNodes.duplicate"));
        }
        List<String> base = baseNodes();
        if (base.isEmpty()) {
            return Result.error(Keys.NODES, msg("page.addNodes.noBase"));
        }
        String ref = reference(base);
        if (!base.contains(ref)) {
            return Result.error(Keys.REFERENCE_NODE, msg("page.addNodes.badReference", ref, String.join(", ", base)));
        }
        Set<String> all = new LinkedHashSet<>(base);
        all.addAll(add);
        set(Keys.INTERNAL_BASE_NODES, base);
        if (!new ArrayList<>(all).equals(getList(Keys.NODES))) {
            set(Keys.NODES, new ArrayList<>(all));
        }
        return Result.ok();
    }

    private String reference(List<String> base) {
        String r = getString(Keys.REFERENCE_NODE);
        return r == null || r.isBlank() ? base.getFirst() : r.trim();
    }

    /** 读出参考节点上的 cluster-lake 实例定义，安装时在新节点上复建。 */
    @Override
    public boolean onNext() {
        String ref = reference(baseNodes());
        Host h = Nodes.host(hosts(), ref);
        if (h == null) {
            error(msg("page.addNodes.badReference", ref, String.join(", ", baseNodes())));
            return false;
        }
        Inventory inv = Inventory.read(h, getString(Keys.DIR));
        List<Instance> lake = inv.instances().values().stream().filter(i -> i.type() == DbType.CLUSTER_LAKE).toList();
        set(Keys.INTERNAL_REFERENCE, lake.stream().map(Instance::render)
                .collect(Collectors.joining(ReplicateDatabasesAction.SEPARATOR)));
        info(lake.isEmpty() ? msg("page.addNodes.nothing", ref)
                : msg("page.addNodes.replicate", ref, lake.stream().map(Instance::name).collect(Collectors.joining(", "))));
        return true;
    }
}
