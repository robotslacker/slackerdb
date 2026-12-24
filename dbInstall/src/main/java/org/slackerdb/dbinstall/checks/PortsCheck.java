package org.slackerdb.dbinstall.checks;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.Targets;
import org.slackerdb.dbinstall.actions.ReplicateDatabasesAction;
import org.slackerdb.dbinstall.model.Instance;
import org.slackerdb.dbinstall.model.Inventory;
import org.slackerdb.dbinstall.model.NodeLayout;
import org.slackerdb.dbinstall.model.Parameters;
import org.slackerdb.dbinstall.model.SiloSettings;
import org.slackerdb.installer.Host;
import org.slackerdb.installer.Result;
import org.slackerdb.installer.SystemCheck;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code ports}：本次在这个节点上要用的全部端口（silo、dbdesk、数据库和代理）都可用，一次列出所有问题。
 * <ul>
 *   <li>两个服务用了同一个端口，或端口属于本节点已有的数据库、dbdesk（即使它们没有启动）：失败；</li>
 *   <li>已有进程在监听：失败。本安装已有的同一个服务在用时通过（重复安装）；</li>
 *   <li>同名数据库已存在且定义相同：通过（重复执行时跳过）；定义不同：失败，提示改用 alterDatabase。</li>
 * </ul>
 */
public class PortsCheck extends SystemCheck {

    private static final Pattern DESK_PORT = Pattern.compile("(?m)^DBDESK_PORT=(\\d+)\\s*$");

    @Override
    public void init() {
        setId("ports");
        setDescription(msg("check.ports.title"));
        setHint(msg("check.port.hint"));
    }

    @Override
    public Result check(Host host) {
        Operation op = Operation.of(getString(Keys.OPERATION));
        NodeLayout l = new NodeLayout(host.installDir(), host.isWindows());
        Inventory inv = Inventory.read(host, host.installDir());
        Ports ports = new Ports(host);

        // 已有的服务：即使现在没有启动，端口也是它们的
        int desk = deskPort(host, l);
        boolean installsDesk = op.installsProgram() && list(getString(Keys.COMPONENTS)).contains("dbdesk");
        if (desk > 0 && !installsDesk) {
            ports.owners.put(desk, msg("check.ports.desk"));
        }
        List<Instance> wanted = wanted(op, host.name());
        for (Instance i : inv.instances().values()) {
            if (wanted.stream().noneMatch(w -> w.name().equals(i.name()))) {
                i.ports().forEach(p -> ports.owners.put(p, msg("check.ports.database", i.name())));
            }
        }

        SiloSettings silo = isCluster() ? SiloSettings.fromVars(this::getString, this::getNodeDirs) : null;
        if (silo != null && silo.runsOn(host.name())) {
            boolean ours = host.exists(l.siloLayout());
            ports.use(silo.port(), "silo", ours);
            ports.use(silo.consolePort(), msg("check.ports.siloConsole"), ours);
        }
        if (installsDesk && getInt(Keys.CONSOLE_PORT) != null) {
            ports.use(getInt(Keys.CONSOLE_PORT), msg("check.ports.desk"), desk == getInt(Keys.CONSOLE_PORT));
        }
        for (Instance want : wanted) {
            Instance have = inv.get(want.name());
            if (op == Operation.ALTER_DATABASE) {
                if (have == null) {
                    continue;
                }
                want = have.withChanges(Instance.fromVars(this::getString, Parameters.defaults(), have.type()));
            } else if (have != null && !have.sameDefinition(want)) {
                return Result.error(msg(op == Operation.INSTALL ? "check.dbPorts.conflictInstall" : "check.dbPorts.conflict", want.name()));
            }
            for (int p : want.ports()) {
                ports.use(p, msg("check.ports.database", want.name()), have != null && have.ports().contains(p));
            }
        }
        if (!ports.problems.isEmpty()) {
            return Result.error(String.join("\n", ports.problems));
        }
        return ports.checked.isEmpty() ? Result.ok() : Result.info(msg("check.ports.free", String.join(", ", ports.checked)));
    }

    /** 本次在这个节点上创建或修改的数据库。 */
    private List<Instance> wanted(Operation op, String node) {
        if (op == Operation.ADD_NODES) {
            return ReplicateDatabasesAction.references(getString(Keys.INTERNAL_REFERENCE));
        }
        boolean creates = Operation.createsDatabase(this::getString);
        if ((creates && Targets.includes(Operation.CREATE_DATABASE, k -> list(getString(k)), node)) || op == Operation.ALTER_DATABASE) {
            return List.of(Instance.fromVars(this::getString, Parameters.defaults()));
        }
        return List.of();
    }

    private static int deskPort(Host host, NodeLayout l) {
        if (!host.exists(l.deskEnv())) {
            return 0;
        }
        Matcher m = DESK_PORT.matcher(host.readText(l.deskEnv()));
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    private static List<String> list(String commaSeparated) {
        if (commaSeparated == null || commaSeparated.isBlank()) {
            return List.of();
        }
        return List.of(commaSeparated.trim().split("\\s*,\\s*"));
    }

    /** 一个节点上的端口：谁在用、有什么问题。 */
    private final class Ports {
        private final Host host;
        private final Map<Integer, String> owners = new LinkedHashMap<>();
        private final List<String> problems = new ArrayList<>();
        private final List<String> checked = new ArrayList<>();

        Ports(Host host) {
            this.host = host;
        }

        /** {@code ours}：这个端口现在就属于本安装的同一个服务，正在监听也没有问题。 */
        void use(int port, String owner, boolean ours) {
            String other = owners.putIfAbsent(port, owner);
            if (other != null) {
                problems.add(msg("check.ports.clash", port, owner, other));
            } else if (!ours && host.isPortInUse(port)) {
                problems.add(msg("check.ports.inUse", port, owner));
            } else {
                checked.add(msg("check.ports.item", port, owner));
            }
        }
    }
}
