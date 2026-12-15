package org.slackerdb.installer.internal.step;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.InstallerRuntime;
import org.slackerdb.installer.internal.config.Templates;
import org.slackerdb.installer.internal.engine.NodeContext;
import org.slackerdb.installer.internal.engine.NodeLog;
import org.slackerdb.installer.internal.engine.PrivilegedScript;
import org.slackerdb.installer.internal.journal.Journal;
import org.slackerdb.installer.internal.journal.TargetFiles;
import org.slackerdb.installer.internal.response.ActionSpec;
import org.slackerdb.installer.internal.service.ServiceManager;
import org.slackerdb.installer.internal.target.ExecResult;
import org.slackerdb.installer.internal.target.Shell;
import org.slackerdb.installer.internal.target.Target;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/** 步骤的上下文：在 {@link NodeContext} 之上提供记账的文件操作、特权执行、服务托管和模板。 */
public final class StepContext extends NodeContext {

    public static final Duration PRIVILEGED_TIMEOUT = Duration.ofMinutes(10);

    private final Journal journal;
    private final TargetFiles files;
    private final PrivilegedScript script;
    private final Map<String, Object> vars;
    private final BooleanSupplier abort;

    public StepContext(InstallerRuntime runtime, ActionSpec spec, Target target, NodeLog log, Journal journal,
                       PrivilegedScript script, Map<String, Object> vars, BooleanSupplier abort) {
        super(runtime, spec, target, log);
        this.journal = journal;
        this.files = new TargetFiles(target, journal, false);
        this.script = script;
        this.vars = vars == null ? new ConcurrentHashMap<>() : vars;
        this.abort = abort == null ? () -> false : abort;
    }

    /** 记账的文件操作：新建的目录/文件失败时会被清理，数据路径受保护。 */
    public TargetFiles files() {
        return files;
    }

    public Journal journal() {
        return journal;
    }

    /**
     * 以 root/管理员执行命令。没有权限时写入 root 脚本，不算失败。
     *
     * @return true 表示已立即执行；false 表示已写入脚本、等待用户执行
     * @throws StepException 有权限但执行失败
     */
    public boolean privileged(String description, List<String> command) {
        if (target.privilege().canElevate()) {
            ExecResult r = target.execPrivileged(command, PRIVILEGED_TIMEOUT);
            if (!r.ok()) {
                throw new StepException(r.describeFailure(description));
            }
            log.info(I18n.t("step.privilegedDone"), description);
            return true;
        }
        script.add(description, target.platform().isWindows() ? Shell.joinCmd(command) : Shell.join(command));
        log.warn(I18n.t("step.privilegedScripted"), description);
        return false;
    }

    public boolean privileged(String description, String... command) {
        return privileged(description, List.of(command));
    }

    /** 以 root/管理员执行一段 shell 脚本（POSIX sh / Windows cmd）。语义同 {@link #privileged}。 */
    public boolean privilegedShell(String description, String shellScript) {
        if (target.privilege().canElevate()) {
            ExecResult r = target.execPrivilegedShell(shellScript, PRIVILEGED_TIMEOUT);
            if (!r.ok()) {
                throw new StepException(r.describeFailure(description));
            }
            log.info(I18n.t("step.privilegedDone"), description);
            return true;
        }
        script.add(description, shellScript);
        log.warn(I18n.t("step.privilegedScripted"), description);
        return false;
    }

    /** 当前平台的服务托管方式（Linux 为 systemd，Windows 为 WinSW，可由产品替换）。 */
    public ServiceManager services() {
        return runtime.serviceManagerFor(platform())
                .orElseThrow(() -> new StepException(I18n.t("step.noServiceManager", platform())));
    }

    /** 模板内置变量：installDir、node、platform、user、product、version。 */
    public Map<String, Object> templateVars() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("installDir", installDir());
        m.put("node", node());
        m.put("platform", platform().id());
        m.put("user", target.user());
        m.put("product", product().id());
        m.put("version", product().version());
        return m;
    }

    /** 渲染产品 classpath 上的模板；额外变量覆盖内置变量。 */
    public String renderTemplate(String resource, Map<String, ?> extraVars) {
        Map<String, Object> all = templateVars();
        if (extraVars != null) {
            all.putAll(extraVars);
        }
        return Templates.render(Templates.load(runtime.resourceLoader(), resource), all);
    }

    /** 同一节点上各步骤之间共享的数据。 */
    public Map<String, Object> vars() {
        return vars;
    }

    /** 用户是否请求中止（长时间步骤可以自己检查并提前结束）。 */
    public boolean abortRequested() {
        return abort.getAsBoolean();
    }
}
