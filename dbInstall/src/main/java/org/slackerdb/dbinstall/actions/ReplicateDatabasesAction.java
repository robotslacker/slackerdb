package org.slackerdb.dbinstall.actions;

import org.slackerdb.dbinstall.DbType;
import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.model.Instance;
import org.slackerdb.installer.ActionContext;

import java.util.ArrayList;
import java.util.List;

/**
 * addNodes：在新节点上复建参考节点的全部 cluster-lake 实例（定义取自参考节点的 instance.yaml，
 * 由添加节点页在进入安装前读好）。单机类型的库只属于原节点，不复制。
 */
public class ReplicateDatabasesAction extends DbAction {

    /** 多个 instance.yaml 存在同一个内部变量里时的分隔行。 */
    public static final String SEPARATOR = "\n---\n";

    @Override
    public void init() {
        setId("ReplicateDatabases");
        setDisplayName(msg("action.replicate.name"));
    }

    @Override
    public boolean isEnabled() {
        return operation() == Operation.ADD_NODES;
    }

    @Override
    public void execute(ActionContext ctx) {
        List<Instance> refs = references(getString(Keys.INTERNAL_REFERENCE));
        if (refs.isEmpty()) {
            ctx.log(msg("action.replicate.none"));
            return;
        }
        for (Instance i : refs) {
            InstanceOps.create(ctx, i, shared(ctx));
        }
        InstanceOps.syncDesk(ctx, List.of());
    }

    public static List<Instance> references(String text) {
        List<Instance> out = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return out;
        }
        for (String doc : text.split("\n---\n")) {
            if (!doc.isBlank()) {
                Instance i = Instance.parse(doc);
                if (i.type() == DbType.CLUSTER_LAKE) {
                    out.add(i);
                }
            }
        }
        return out;
    }
}
