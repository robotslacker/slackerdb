package org.slackerdb.dbinstall.checks;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.model.NodeLayout;
import org.slackerdb.installer.Host;
import org.slackerdb.installer.Result;
import org.slackerdb.installer.SystemCheck;

/** {@code console.port}：dbdesk 的端口空闲（或者就是本安装已有的 dbdesk 在用，重复安装时）。 */
public class ConsolePortCheck extends SystemCheck {

    @Override
    public void init() {
        setId("console.port");
        setDescription(msg("check.consolePort.title"));
        setHint(msg("check.port.hint"));
    }

    @Override
    public Result check(Host host) {
        Operation op = Operation.of(getString(Keys.OPERATION));
        String components = getString(Keys.COMPONENTS);
        if (!op.installsProgram() || components == null || !components.contains("dbdesk")) {
            return Result.ok();
        }
        Integer port = getInt(Keys.CONSOLE_PORT);
        if (port == null || !host.isPortInUse(port)) {
            return Result.ok();
        }
        NodeLayout l = new NodeLayout(getString(Keys.DIR), host.isWindows());
        if (host.exists(l.deskEnv()) && host.readText(l.deskEnv()).contains("DBDESK_PORT=" + port + "\n")) {
            return Result.ok();
        }
        return Result.error(msg("check.port.inUse", port));
    }
}
