package org.slackerdb.dbinstall.pages;

import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.Targets;
import org.slackerdb.dbinstall.actions.AlterDatabaseAction;
import org.slackerdb.dbinstall.actions.ConsoleAction;
import org.slackerdb.dbinstall.actions.CreateDatabaseAction;
import org.slackerdb.dbinstall.actions.DropDatabaseAction;
import org.slackerdb.dbinstall.actions.PrepareNodeAction;
import org.slackerdb.dbinstall.actions.ProgramFilesAction;
import org.slackerdb.dbinstall.actions.RemoveNodeAction;
import org.slackerdb.dbinstall.actions.ReplicateDatabasesAction;
import org.slackerdb.dbinstall.actions.SharedProbeAction;
import org.slackerdb.dbinstall.actions.SiloAction;
import org.slackerdb.dbinstall.actions.SiloReadyAction;
import org.slackerdb.installer.InstallPage;

import java.util.List;

/**
 * 安装页：全部操作共用一个动作列表，每个动作按 {@code operation} 决定是否执行。
 * 执行的节点：addNodes 只在新节点上，removeNodes 只在被移除的节点上，建库/删库可以指定节点。
 */
public class DbInstallPage extends InstallPage {

    @Override
    public void init() {
        addAction(ProgramFilesAction.class);
        addAction(PrepareNodeAction.class);
        addAction(SiloAction.class);
        addAction(SiloReadyAction.class);
        addAction(SharedProbeAction.class);
        addAction(ConsoleAction.class);
        addAction(ReplicateDatabasesAction.class);
        addAction(CreateDatabaseAction.class);
        addAction(DropDatabaseAction.class);
        addAction(AlterDatabaseAction.class);
        addAction(RemoveNodeAction.class);
    }

    private Operation op() {
        return OperationPage.op(this::getString);
    }

    @Override
    public List<String> getTargetNodes() {
        return Targets.of(op(), this::getList);
    }

    @Override
    public boolean isProgramInstall() {
        return op().installsProgram();
    }
}
