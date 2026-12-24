package org.slackerdb.dbinstall.actions;

import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.model.Instance;
import org.slackerdb.installer.ActionContext;

import java.util.List;

/** createDatabase：在目标节点上创建实例（定义相同的已有实例跳过，可重复执行）。 */
public class CreateDatabaseAction extends DbAction {

    @Override
    public void init() {
        setId("CreateDatabase");
        setDisplayName(msg("action.create.name"));
    }

    @Override
    public boolean isEnabled() {
        return operation() == Operation.CREATE_DATABASE;
    }

    @Override
    public void execute(ActionContext ctx) {
        Instance want = Instance.fromVars(this::getString, catalog());
        InstanceOps.create(ctx, want, shared(ctx));
        InstanceOps.syncDesk(ctx, List.of());
    }
}
