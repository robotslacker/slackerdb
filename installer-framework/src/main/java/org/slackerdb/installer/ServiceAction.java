package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.service.ServiceSpec;
import org.slackerdb.installer.internal.step.Steps;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 注册一个系统服务（Linux：systemd，Windows：WinSW），服务进程在前台运行。可选：安装后启动并等待端口就绪。
 *
 * <pre>
 * public class DbServerService extends ServiceAction {
 *     public void init() {
 *         setServiceName("demo-server");
 *         setDescription("Demo Server");
 *         setCommand("${installDir}/bin/demo-server", "--conf", "${installDir}/conf/server.conf");
 *         setWaitForPort("db.port", Duration.ofSeconds(60));
 *     }
 * }
 * </pre>
 *
 * <ul>
 *   <li>没有 root/管理员权限时：注册与启动命令写入 root 脚本，安装结束时提示用户执行；不算失败。</li>
 *   <li>重复安装时更新服务定义并重启。</li>
 *   <li>安装失败时：本次注册的服务会被注销。</li>
 *   <li>如果流程中有 {@link ServiceOptionsPage}，会遵从用户在那一页的选择（是否注册、是否启动、运行用户）；
 *       用了 {@link SummaryPage#addStartOption} 时遵从摘要页上是否启动的选择。</li>
 * </ul>
 */
public class ServiceAction extends InstallAction {

    private String serviceName;
    private String description;
    private final List<String> command = new ArrayList<>();
    private String user;
    private String workDir;
    private final Map<String, String> env = new LinkedHashMap<>();
    private final List<String> after = new ArrayList<>();
    private boolean startAfterInstall = true;
    private boolean alwaysStart;
    private String waitPort;
    private Duration waitTimeout = Duration.ofSeconds(60);

    protected final void setServiceName(String name) {
        this.serviceName = name;
    }

    protected final void setDescription(String description) {
        this.description = description;
    }

    /** 启动命令；参数中可以用 {@code ${变量}}。 */
    protected final void setCommand(String... command) {
        this.command.clear();
        this.command.addAll(List.of(command));
    }

    /** 运行用户；不设置时用 ServiceOptionsPage 的选择，再不然用安装用户。 */
    protected final void setUser(String user) {
        this.user = user;
    }

    /** 工作目录，默认安装目录。 */
    protected final void setWorkDir(String dir) {
        this.workDir = dir;
    }

    protected final void setEnv(String name, String value) {
        env.put(name, value);
    }

    /** 先启动这些服务。 */
    protected final void setAfter(String... services) {
        after.addAll(List.of(services));
    }

    protected final void setStartAfterInstall(boolean start) {
        this.startAfterInstall = start;
    }

    /** 不管用户是否选择“安装后立即启动”都启动：后面的安装步骤要用到这个服务时使用。 */
    protected final void setAlwaysStart(boolean always) {
        this.alwaysStart = always;
    }

    /**
     * 启动后等待端口可连接。
     *
     * @param portOrKey 端口号，或保存端口的变量 key（如 {@code db.port}）
     */
    protected final void setWaitForPort(String portOrKey, Duration timeout) {
        this.waitPort = portOrKey;
        this.waitTimeout = timeout;
    }

    protected final void setWaitForPort(int port, Duration timeout) {
        setWaitForPort(String.valueOf(port), timeout);
    }

    public final String getServiceName() {
        return serviceName;
    }

    @Override
    public String describe() {
        if (!super.describe().equals(getId()) || serviceName == null) {
            return super.describe();
        }
        return I18n.t("action.service.describe", serviceName, (starts() ? I18n.t("action.service.andStart") : ""));
    }

    private boolean starts() {
        return startAfterInstall && (alwaysStart || ServiceOptionsPage.isStartChosen());
    }

    @Override
    public void execute(ActionContext ctx) {
        if (serviceName == null || command.isEmpty()) {
            throw new IllegalStateException(I18n.t("action.service.notConfigured", getId()));
        }
        boolean hasOptions = ServiceOptionsPage.isActive();
        if (hasOptions && !ctx.getBool(ServiceOptionsPage.REGISTER)) {
            ctx.log(I18n.t("action.service.skipped", serviceName, ctx.path("bin")));
            return;
        }
        String runAs = user != null ? user
                : (hasOptions && ctx.getString(ServiceOptionsPage.USER) != null
                ? ctx.getString(ServiceOptionsPage.USER) : ctx.step().target().user());
        ServiceSpec.Builder b = ServiceSpec.builder(serviceName)
                .description(description != null ? description : serviceName)
                .user(ctx.expand(runAs))
                .command(command.stream().map(ctx::expand).toList())
                .workDir(workDir != null ? ctx.expand(workDir) : ctx.installDir());
        env.forEach((k, v) -> b.env(k, ctx.expand(v)));
        if (!after.isEmpty()) {
            b.after(after.toArray(String[]::new));
        }
        Steps.registerService(b.build()).execute(ctx.step());
        if (!starts()) {
            if (startAfterInstall) {
                ctx.log(I18n.t("action.service.notStarted", serviceName));
            }
            return;
        }
        Steps.startService(serviceName).execute(ctx.step());
        if (waitPort != null) {
            String p = waitPort.matches("\\d+") ? waitPort : ctx.getString(waitPort);
            if (p == null || !p.matches("\\d+")) {
                throw new IllegalStateException(I18n.t("action.service.badPort", getId(), waitPort));
            }
            Steps.waitTcp(Integer.parseInt(p), waitTimeout, serviceName).execute(ctx.step());
        }
    }
}
