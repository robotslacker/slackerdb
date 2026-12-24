package org.slackerdb.dbinstall.pages;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.Targets;
import org.slackerdb.dbinstall.actions.ConsoleAction;
import org.slackerdb.dbinstall.actions.ReplicateDatabasesAction;
import org.slackerdb.dbinstall.actions.SharedProbeAction;
import org.slackerdb.dbinstall.model.Instance;
import org.slackerdb.dbinstall.model.NodeLayout;
import org.slackerdb.dbinstall.model.Parameters;
import org.slackerdb.dbinstall.model.SharedSettings;
import org.slackerdb.dbinstall.model.SiloSettings;
import org.slackerdb.installer.FinishPage;
import org.slackerdb.installer.Host;
import org.slackerdb.installer.NodesPage;
import org.slackerdb.installer.ServiceOptionsPage;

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
        boolean installWithDb = op == Operation.INSTALL && DatabasePage.creates(vars());
        setSuccessMessage(msg(installWithDb ? "finish.installWithDatabase" : "finish." + op.value(), db == null ? "" : db));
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
            case ALTER_DATABASE -> info(msg("finish.alter.restart", serviceCommand("restart",
                    List.of("slackerdb-" + db + "-server", "slackerdb-" + db + "-proxy"))));
            case INSTALL -> listNodes();
            default -> {
            }
        }
        if (DbSummaryPage.startsServices(vars()) && !getBool(ServiceOptionsPage.START)) {
            info(msg("finish.notStarted", serviceCommand("start", newServices(op))));
        }
        if (op.installsProgram() && isCluster()) {
            checkSharedVisibility();
        }
    }

    /** 逐个节点列出装好的服务和访问地址。 */
    private void listNodes() {
        SiloSettings silo = isCluster() ? SiloSettings.fromVars(this::getString, this::getNodeDirs) : null;
        Instance db = DatabasePage.creates(vars()) ? Instance.fromVars(this::getString, Parameters.defaults()) : null;
        StringBuilder out = new StringBuilder();
        for (String node : getNodes()) {
            String address = silo != null && silo.runsOn(node) ? silo.addressOf(node)
                    : NodesPage.LOCAL.equals(node) ? localAddress() : node;
            List<String> items = new ArrayList<>();
            if (getList(Keys.COMPONENTS).contains("dbdesk")) {
                items.add(msg("finish.node.desk", SiloSettings.url(address, getInt(Keys.CONSOLE_PORT))));
            }
            if (silo != null && silo.runsOn(node)) {
                items.add(msg("finish.node.siloConsole", silo.consoleUrl(node)));
                items.add(msg("finish.node.siloS3", silo.endpoint(node)));
            }
            if (db != null && Targets.includes(Operation.CREATE_DATABASE, this::getList, node)) {
                items.add(db.proxyEnabled() ? msg("finish.node.databaseProxy", db.name(), address, db.port(), db.proxyPort())
                        : msg("finish.node.database", db.name(), address, db.port()));
            }
            if (!items.isEmpty()) {
                out.append('\n').append(msg("finish.node", node));
                items.forEach(i -> out.append("\n    ").append(i));
            }
        }
        if (!out.isEmpty()) {
            info(msg("finish.nodes") + out + (silo == null ? "" : "\n" + msg("finish.siloLogin")));
        }
    }

    /** 本次注册的、按用户的选择没有启动的服务。 */
    private List<String> newServices(Operation op) {
        List<Instance> dbs = op == Operation.ADD_NODES
                ? ReplicateDatabasesAction.references(getString(Keys.INTERNAL_REFERENCE))
                : DatabasePage.creates(vars()) ? List.of(Instance.fromVars(this::getString, Parameters.defaults())) : List.of();
        List<String> out = new ArrayList<>();
        for (Instance i : dbs) {
            out.add(i.serverService());
            if (i.proxyEnabled()) {
                out.add(i.proxyService());
            }
        }
        if (op.installsProgram() && getList(Keys.COMPONENTS).contains("dbdesk")) {
            out.add(ConsoleAction.SERVICE);
        }
        return out;
    }

    /** 启动或重启服务的命令；Linux 与 Windows 节点混合时两种都给出，Windows 的程序目录可能各不相同。 */
    private String serviceCommand(String verb, List<String> services) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (Host h : hosts()) {
            if (h.isWindows()) {
                NodeLayout l = new NodeLayout(h.installDir(), true);
                services.forEach(s -> out.add(l.path("service/" + s + ".exe") + " " + verb));
            } else {
                out.add("sudo systemctl " + verb + " " + String.join(" ", services));
            }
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
