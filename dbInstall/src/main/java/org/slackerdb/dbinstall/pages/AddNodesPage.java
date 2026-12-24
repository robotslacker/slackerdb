package org.slackerdb.dbinstall.pages;

import org.slackerdb.dbinstall.DbType;
import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.actions.ReplicateDatabasesAction;
import org.slackerdb.dbinstall.model.Instance;
import org.slackerdb.dbinstall.model.Inventory;
import org.slackerdb.installer.FormPage;
import org.slackerdb.installer.Host;
import org.slackerdb.installer.Node;
import org.slackerdb.installer.NodesPage;
import org.slackerdb.installer.Result;

import java.util.ArrayList;
import java.util.List;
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
        addNodesField(Keys.ADD_NODES, msg("page.addNodes.nodes")).required().help(msg("page.addNodes.nodes.help"));
        addTextField(Keys.REFERENCE_NODE, msg("page.addNodes.reference")).optional()
                .help(msg("page.addNodes.reference.help"));
    }

    @Override
    public boolean isVisible() {
        return OperationPage.op(this::getString) == Operation.ADD_NODES;
    }

    /** 已有节点（带各自的设置）：install.nodes 去掉新节点，包括上次通过校验时合并进去、之后又从新节点里删掉的。 */
    private List<Node> baseNodes() {
        List<String> add = getList(Keys.ADD_NODES);
        List<String> merged = getList(Keys.INTERNAL_MERGED_NODES);
        return getNodeList(Keys.NODES).isEmpty() && !isCluster() ? List.of(Node.of(NodesPage.LOCAL))
                : getNodeList(Keys.NODES).stream().filter(n -> !add.contains(n.host()) && !merged.contains(n.host())).toList();
    }

    @Override
    public Result validate() {
        List<Node> add = getNodeList(Keys.ADD_NODES);
        if (add.size() != add.stream().map(Node::host).distinct().count()) {
            return Result.error(Keys.ADD_NODES, msg("page.addNodes.duplicate"));
        }
        List<Node> baseNodes = baseNodes();
        List<String> base = baseNodes.stream().map(Node::host).toList();
        if (base.isEmpty()) {
            return Result.error(Keys.NODES, msg("page.addNodes.noBase"));
        }
        String ref = reference(base);
        if (!base.contains(ref)) {
            return Result.error(Keys.REFERENCE_NODE, msg("page.addNodes.badReference", ref, String.join(", ", base)));
        }
        List<Node> all = new ArrayList<>(baseNodes);
        all.addAll(add);
        set(Keys.INTERNAL_MERGED_NODES, add.stream().map(Node::host).toList());
        if (!all.equals(getNodeList(Keys.NODES))) {
            set(Keys.NODES, all);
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
        List<String> base = baseNodes().stream().map(Node::host).toList();
        String ref = reference(base);
        Host h = Nodes.host(hosts(), ref);
        if (h == null) {
            error(msg("page.addNodes.badReference", ref, String.join(", ", base)));
            return false;
        }
        Inventory inv = Inventory.read(h, h.installDir());
        List<Instance> lake = inv.instances().values().stream().filter(i -> i.type() == DbType.CLUSTER_LAKE).toList();
        for (Instance i : lake) {
            var want = SharedStoragePage.type(vars());
            if (!i.sameMetadataType(want)) {
                error(msg("page.database.metadataType", i.name(),
                        i.metadataType() == null ? "postgres / quack" : i.metadataType().value(), want.value()));
                return false;
            }
        }
        set(Keys.INTERNAL_REFERENCE, lake.stream().map(Instance::render)
                .collect(Collectors.joining(ReplicateDatabasesAction.SEPARATOR)));
        info(lake.isEmpty() ? msg("page.addNodes.nothing", ref)
                : msg("page.addNodes.replicate", ref, lake.stream().map(Instance::name).collect(Collectors.joining(", "))));
        return true;
    }
}
