package org.slackerdb.installer.fulldemo;

import org.slackerdb.installer.ActionContext;
import org.slackerdb.installer.FormPage;
import org.slackerdb.installer.InstallAction;
import org.slackerdb.installer.InstallFilesAction;
import org.slackerdb.installer.InstallPage;
import org.slackerdb.installer.NodeDirs;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** 与 {@link FullDemoInstaller} 相同，另有一个只装到选中节点的 agent（每个节点有自己的目录），全部节点启动后才检查。 */
public class NodeDirsDemoInstaller extends FullDemoInstaller {

    static final AtomicInteger STARTED = new AtomicInteger();

    @Override
    protected Class<? extends InstallPage> installPage() {
        return AgentInstallPage.class;
    }

    @Override
    protected Class<? extends FormPage> settingsPage() {
        return AgentSettingsPage.class;
    }

    public static class AgentSettingsPage extends DemoSettingsPage {
        @Override
        public void init() {
            super.init();
            addChoice("agent.mode", "Agent").choice("off", "Off").choice("on", "On").choice("cloud", "Cloud")
                    .unavailableWhen("cloud", () -> "no cloud here").defaultValue("on");
            addNodeDirsField("agent.nodes", "Agent nodes").visibleWhen(v -> "on".equals(v.getString("agent.mode")));
        }
    }

    public static class AgentInstallPage extends InstallPage {
        @Override
        public void init() {
            addAction(AgentFiles.class);
            addAction(AgentStart.class);
            addAction(AgentReady.class);
        }
    }

    public static class AgentFiles extends InstallFilesAction {
        @Override
        protected List<String> extraComponents(ActionContext ctx) {
            return getNodeDirs("agent.nodes").stream().map(NodeDirs::host).anyMatch(ctx.node()::equals) ? List.of("agent") : List.of();
        }
    }

    public static class AgentStart extends InstallAction {
        @Override
        public void execute(ActionContext ctx) {
            if ("n2".equals(ctx.node()) && ctx.exists("${installDir}/../FAIL")) {
                throw new IllegalStateException("agent broken on n2");
            }
            try {
                Thread.sleep("n5".equals(ctx.node()) ? 300 : 0);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            STARTED.incrementAndGet();
        }
    }

    public static class AgentReady extends InstallAction {
        @Override
        public void init() {
            setWaitForAllNodes(true);
        }

        @Override
        public void execute(ActionContext ctx) {
            ctx.writeText("ready", String.valueOf(STARTED.get()));
        }
    }
}
