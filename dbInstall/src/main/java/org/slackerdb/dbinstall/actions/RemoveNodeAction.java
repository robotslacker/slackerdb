package org.slackerdb.dbinstall.actions;

import org.slackerdb.dbinstall.Operation;
import org.slackerdb.installer.ActionContext;

/**
 * removeNodes：在被移除的节点上停止并注销全部服务，删除安装目录（数据目录保留，D11）。
 * 共享存储和元数据库中的数据属于整个集群，不受影响。
 */
public class RemoveNodeAction extends DbAction {

    @Override
    public void init() {
        setId("RemoveNode");
        setDisplayName(msg("action.remove.name"));
    }

    @Override
    public boolean isEnabled() {
        return operation() == Operation.REMOVE_NODES;
    }

    @Override
    public void execute(ActionContext ctx) {
        if (ctx.removeInstallation()) {
            ctx.log(msg("action.remove.done", ctx.node(), ctx.installDir()));
        } else {
            ctx.warn(msg("action.remove.deferred", ctx.node(), ctx.installDir()));
        }
    }
}
