package org.slackerdb.dbinstall.checks;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.Targets;
import org.slackerdb.dbinstall.actions.ReplicateDatabasesAction;
import org.slackerdb.dbinstall.model.Instance;
import org.slackerdb.dbinstall.model.Inventory;
import org.slackerdb.dbinstall.model.Parameters;
import org.slackerdb.installer.Host;
import org.slackerdb.installer.Result;
import org.slackerdb.installer.SystemCheck;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code db.ports}：要创建（或修改）的实例的端口在目标节点上可用。
 * <ul>
 *   <li>同名实例已存在且定义相同：通过（重复执行时跳过）；定义不同：失败，提示改用 alterDatabase；</li>
 *   <li>端口被本节点其他实例占用，或已有进程在监听：失败。</li>
 * </ul>
 * addNodes 时检查要复建的全部实例。
 */
public class DbPortsCheck extends SystemCheck {

    @Override
    public void init() {
        setId("db.ports");
        setDescription(msg("check.dbPorts.title"));
        setHint(msg("check.port.hint"));
    }

    @Override
    public Result check(Host host) {
        Operation op = Operation.of(getString(Keys.OPERATION));
        List<Instance> wanted = new ArrayList<>();
        switch (op) {
            case CREATE_DATABASE, ALTER_DATABASE -> wanted.add(Instance.fromVars(this::getString, Parameters.defaults()));
            case ADD_NODES -> wanted.addAll(ReplicateDatabasesAction.references(getString(Keys.INTERNAL_REFERENCE)));
            default -> {
                return Result.ok();
            }
        }
        if (!Targets.includes(op, k -> list(getString(k)), host.name())) {
            return Result.ok();
        }
        Inventory inv = Inventory.read(host, getString(Keys.DIR));
        for (Instance want : wanted) {
            Instance have = inv.get(want.name());
            if (op == Operation.ALTER_DATABASE) {
                if (have == null) {
                    continue;
                }
                want = have.withChanges(Instance.fromVars(this::getString, Parameters.defaults(), have.type()));
            } else if (have != null) {
                if (have.sameDefinition(want)) {
                    continue;
                }
                return Result.error(msg("check.dbPorts.conflict", want.name()));
            }
            for (int port : want.ports()) {
                for (Instance other : inv.instances().values()) {
                    if (!other.name().equals(want.name()) && other.ports().contains(port)) {
                        return Result.error(msg("check.dbPorts.usedBy", port, other.name()));
                    }
                }
                boolean ours = have != null && have.ports().contains(port);
                if (!ours && host.isPortInUse(port)) {
                    return Result.error(msg("check.port.inUse", port));
                }
            }
        }
        return Result.ok();
    }

    private static List<String> list(String commaSeparated) {
        if (commaSeparated == null || commaSeparated.isBlank()) {
            return List.of();
        }
        return List.of(commaSeparated.trim().split("\\s*,\\s*"));
    }
}
