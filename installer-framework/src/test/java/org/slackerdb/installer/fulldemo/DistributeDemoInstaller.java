package org.slackerdb.installer.fulldemo;

import org.slackerdb.installer.ActionContext;
import org.slackerdb.installer.InstallAction;
import org.slackerdb.installer.InstallFilesAction;
import org.slackerdb.installer.InstallPage;

/** 与 {@link FullDemoInstaller} 相同，安装页多一个动作：把安装包里的 {@code extra/} 目录和一个文件分发到节点。 */
public class DistributeDemoInstaller extends FullDemoInstaller {

    @Override
    protected Class<? extends InstallPage> installPage() {
        return DistributeInstallPage.class;
    }

    public static class DistributeInstallPage extends InstallPage {
        @Override
        public void init() {
            addAction(InstallFilesAction.class);
            addAction(DistributeExtra.class);
            addAction(DemoConfig.class);
        }
    }

    public static class DistributeExtra extends InstallAction {
        @Override
        public void init() {
            setDisplayName("分发附加文件");
        }

        @Override
        public void execute(ActionContext ctx) {
            ctx.distribute("extra", "plugins");
            ctx.distribute("extra-note.txt", "conf/note-${node}.txt");
        }
    }
}
