package org.slackerdb.dbinstall.pages;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.actions.SharedProbeAction;
import org.slackerdb.dbinstall.model.SharedSettings;
import org.slackerdb.dbinstall.model.SiloSettings;
import org.slackerdb.installer.FinishPage;
import org.slackerdb.installer.Host;

import java.util.ArrayList;
import java.util.List;

/**
 * 完成页：按操作给出下一步提示。增删节点成功后，部署（{@code install.nodes}）变了：
 * 更新变量并声明响应文件已改变，用户保存新的响应文件，之后的操作都用它。
 */
public class DbFinishPage extends FinishPage {

    @Override
    public void onEnter() {
        Operation op = OperationPage.op(this::getString);
        String db = getString(Keys.DB_NAME);
        setSuccessMessage(msg("finish." + op.value(), db == null ? "" : db));
        setFailureMessage(msg("finish.failed"));
        super.onEnter();
        if (!isSucceeded()) {
            return;
        }
        switch (op) {
            case ADD_NODES -> {
                set(Keys.ADD_NODES, null);
                set(Keys.REFERENCE_NODE, null);
                setResponseFileChanged();
            }
            case REMOVE_NODES -> {
                List<String> removed = getList(Keys.REMOVE_NODES);
                set(Keys.NODES, new ArrayList<>(getNodeList(Keys.NODES).stream().filter(n -> !removed.contains(n.host())).toList()));
                set(Keys.REMOVE_NODES, null);
                setResponseFileChanged();
            }
            case ALTER_DATABASE -> info(msg("finish.alter.restart", restartCommand(db)));
            case INSTALL -> {
                SiloSettings silo = isCluster() ? SiloSettings.fromVars(this::getString, this::getNodeDirs) : null;
                if (silo != null) {
                    info(msg("finish.silo", String.join(", ", silo.hosts()), silo.consoleUrl()));
                }
            }
            default -> {
            }
        }
        if (op.installsProgram() && isCluster()) {
            checkSharedVisibility();
        }
    }

    /** 重启命令；Linux 与 Windows 节点混合时两种都给出，Windows 的程序目录可能各不相同。 */
    private String restartCommand(String db) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (Host h : hosts()) {
            out.add(h.isWindows() ? new org.slackerdb.dbinstall.model.NodeLayout(h.installDir(), true)
                    .path("service/slackerdb-" + db + "-server.exe") + " restart"
                    : "sudo systemctl restart slackerdb-" + db + "-server slackerdb-" + db + "-proxy");
        }
        return String.join("\n", out);
    }

    /**
     * {@code shared.fs.visibility}（共享文件系统）：每个节点都应该能看到其他节点写的探针文件；看不到说明各节点挂载的不是同一个存储。
     * S3 的可见性已由各节点的探针保证。只提示，不回滚。
     */
    private void checkSharedVisibility() {
        SharedSettings s = SharedSettings.fromVars(this::getString);
        if (s.isS3()) {
            return;
        }
        List<Host> hosts;
        try {
            hosts = hosts();
        } catch (RuntimeException e) {
            return;
        }
        List<String> problems = new ArrayList<>();
        for (Host h : hosts) {
            for (Host other : hosts) {
                String f = s.probeDir() + SharedProbeAction.probeFileName(other.name());
                if (!h.exists(f)) {
                    problems.add(msg("finish.fsInvisible", h.name(), other.name(), f));
                }
            }
        }
        if (!problems.isEmpty()) {
            warn(String.join("\n", problems));
        }
    }
}
