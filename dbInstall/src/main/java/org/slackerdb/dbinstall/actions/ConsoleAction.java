package org.slackerdb.dbinstall.actions;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.model.Instance;
import org.slackerdb.dbinstall.model.NodeLayout;
import org.slackerdb.installer.ActionContext;
import org.slackerdb.installer.ServiceAction;

import java.time.Duration;
import java.util.List;

/**
 * 节点级 Web 控制台 dbdesk（设计 6.1）：每个节点一个，服务名 {@code slackerdb-desk}。
 * 连接列表 {@code node/dbdesk-profiles.json} 与本节点的 databases/ 保持一致，不涉及其他节点。
 */
public class ConsoleAction extends DbAction {

    public static final String SERVICE = "slackerdb-desk";

    @Override
    public void init() {
        setId("Console");
        setDisplayName(msg("action.console.name"));
    }

    @Override
    public boolean isEnabled() {
        return operation().installsProgram() && isComponentSelected("dbdesk");
    }

    @Override
    public void execute(ActionContext ctx) {
        NodeLayout l = layout(ctx);
        String port = getString(Keys.CONSOLE_PORT);
        String jvm = getString(Keys.CONSOLE_JVM);
        ctx.writeText(l.deskEnv(), Instance.comment(msg("console.envHeader")) + "DBDESK_PORT=" + port
                + "\nDBDESK_JAVA_OPTS=" + (jvm == null ? "" : jvm) + "\n");
        ctx.mkdirs(l.logDir("desk"));
        InstanceOps.syncDesk(ctx, List.of());
        new DeskService(l, Jars.desk(ctx, l), port, jvm).execute(ctx);
    }

    static final class DeskService extends ServiceAction {
        DeskService(NodeLayout l, String jar, String port, String jvm) {
            setId("DeskService");
            setServiceName(SERVICE);
            setDescription(msg("service.desk.description"));
            setCommand(l.java(), "$DBDESK_JAVA_OPTS", "-Dfile.encoding=UTF-8",
                    "-Ddbdesk.profiles.file=" + l.deskProfiles(), "-jar", jar, "--port", port);
            setEnv("DBDESK_JAVA_OPTS", jvm == null ? "" : jvm);
            setWorkDir(l.logDir("desk"));
            setWaitForPort(Integer.parseInt(port), Duration.ofSeconds(120));
        }
    }
}
