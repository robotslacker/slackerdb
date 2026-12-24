package org.slackerdb.dbinstall.actions;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.model.SiloSettings;
import org.slackerdb.installer.ActionContext;
import org.slackerdb.installer.InstallFilesAction;

import java.util.List;

/** 复制程序文件（框架动作，按组件裁剪）：只在全新安装和添加节点时执行。 */
public class ProgramFilesAction extends InstallFilesAction {

    @Override
    public boolean isEnabled() {
        return Operation.of(getString(Keys.OPERATION)).installsProgram();
    }

    /** silo 只装到选中的节点。 */
    @Override
    protected List<String> extraComponents(ActionContext ctx) {
        SiloSettings silo = isCluster() ? SiloSettings.fromVars(this::getString, this::getNodeDirs) : null;
        return silo != null && silo.runsOn(ctx.node()) ? List.of("silo") : List.of();
    }
}
