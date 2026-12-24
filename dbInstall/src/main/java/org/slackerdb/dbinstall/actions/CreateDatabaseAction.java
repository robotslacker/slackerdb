package org.slackerdb.dbinstall.actions;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.Targets;
import org.slackerdb.dbinstall.model.Instance;
import org.slackerdb.installer.ActionContext;

import java.util.List;

/** createDatabase，或 install 时一并创建：在目标节点上创建实例（定义相同的已有实例跳过，可重复执行）。 */
public class CreateDatabaseAction extends DbAction {

    @Override
    public void init() {
        setId("CreateDatabase");
        setDisplayName(msg("action.create.name"));
    }

    @Override
    public boolean isEnabled() {
        return Operation.createsDatabase(this::getString);
    }

    @Override
    public void execute(ActionContext ctx) {
        if (!Targets.includes(Operation.CREATE_DATABASE, this::getList, ctx.node())) {
            ctx.log(msg("action.create.notHere", getString(Keys.DB_NAME), ctx.node()));
            return;
        }
        Instance want = Instance.fromVars(this::getString, catalog());
        InstanceOps.create(ctx, want, shared(ctx));
        InstanceOps.syncDesk(ctx, List.of());
    }
}
