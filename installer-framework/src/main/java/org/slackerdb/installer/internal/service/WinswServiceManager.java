package org.slackerdb.installer.internal.service;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.engine.NodeContext;
import org.slackerdb.installer.internal.journal.WritePolicy;
import org.slackerdb.installer.internal.step.StepContext;
import org.slackerdb.installer.internal.step.StepException;
import org.slackerdb.installer.internal.target.ExecResult;
import org.slackerdb.installer.internal.target.Platform;

import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;

/**
 * WinSW（F-SVC-03）：从安装目录里的 WinSW 可执行文件复制出 {@code service/<name>.exe}，
 * 旁边生成同名 xml，再以管理员执行 {@code <name>.exe install}。服务以 LocalSystem 运行。
 *
 * <p>WinSW 可执行文件由发布者放在 {@code resource/windows_amd64/winsw/} 下，随平台 payload 解压到安装目录，
 * 默认位置为 {@code winsw/WinSW-x64.exe}。</p>
 */
public class WinswServiceManager implements ServiceManager {

    private final String winswRelativePath;

    public WinswServiceManager() {
        this("winsw/WinSW-x64.exe");
    }

    public WinswServiceManager(String winswRelativePath) {
        this.winswRelativePath = winswRelativePath;
    }

    @Override
    public String id() {
        return "winsw";
    }

    @Override
    public boolean supports(Platform platform) {
        return platform.isWindows();
    }

    private String exe(NodeContext ctx, String name) {
        return ctx.installPath("service/" + name + ".exe").replace('/', '\\');
    }

    @Override
    public void install(StepContext ctx, ServiceSpec spec) {
        String winsw = ctx.installPath(winswRelativePath);
        if (!ctx.target().exists(winsw)) {
            throw new StepException(I18n.t("service.winsw.missing", winsw, winswRelativePath));
        }
        String exe = ctx.installPath("service/" + spec.name() + ".exe");
        ctx.files().copy(winsw, exe, WritePolicy.OVERWRITE);
        ctx.files().write(ctx.installPath("service/" + spec.name() + ".xml"),
                renderXml(spec, ctx.installPath("logs/service")), WritePolicy.OVERWRITE);
        boolean installedBefore = status(ctx, spec.name()) != ServiceStatus.NOT_INSTALLED;
        String cmd = exe(ctx, spec.name());
        boolean done;
        if (installedBefore) {
            done = ctx.privileged(I18n.t("service.winsw.update", spec.name()), List.of(cmd, "refresh"));
        } else {
            done = ctx.privileged(I18n.t("step.service.register", spec.name()), List.of(cmd, "install"));
        }
        ctx.journal().knownService(spec.name(), id());
        if (done && !installedBefore) {
            ctx.journal().registeredService(spec.name(), id());
        }
    }

    @Override
    public void uninstall(StepContext ctx, String name) {
        String cmd = exe(ctx, name);
        if (!ctx.target().exists(ctx.installPath("service/" + name + ".exe"))) {
            return;
        }
        ctx.privilegedShell(I18n.t("step.service.stop", name), "\"" + cmd + "\" stop >NUL 2>&1 & ver >NUL");
        ctx.privileged(I18n.t("step.service.unregister", name), List.of(cmd, "uninstall"));
    }

    @Override
    public void start(StepContext ctx, String name) {
        ctx.privileged(I18n.t("service.startName", name), List.of(exe(ctx, name), "restart"));
    }

    @Override
    public void stop(StepContext ctx, String name) {
        ctx.privilegedShell(I18n.t("service.stopName", name), "\"" + exe(ctx, name) + "\" stop >NUL 2>&1 & ver >NUL");
    }

    @Override
    public ServiceStatus status(NodeContext ctx, String name) {
        if (!ctx.target().exists(ctx.installPath("service/" + name + ".exe"))) {
            return ServiceStatus.NOT_INSTALLED;
        }
        ExecResult r = ctx.target().exec(List.of(exe(ctx, name), "status"), Duration.ofSeconds(30));
        String s = r.out().toLowerCase();
        if (s.contains("nonexistent")) {
            return ServiceStatus.NOT_INSTALLED;
        }
        if (s.contains("inactive") || s.contains("stopped")) {
            return ServiceStatus.STOPPED;
        }
        if (s.contains("active") || s.contains("started") || s.contains("running")) {
            return ServiceStatus.RUNNING;
        }
        return ServiceStatus.UNKNOWN;
    }

    public static String renderXml(ServiceSpec spec, String logDir) {
        StringBuilder sb = new StringBuilder();
        sb.append(I18n.t("service.winsw.generatedComment"));
        sb.append("<service>\n");
        tag(sb, "id", spec.name());
        tag(sb, "name", spec.name());
        tag(sb, "description", spec.description());
        List<String> command = spec.command();
        String executable = command.getFirst();
        List<String> args = command.subList(1, command.size());
        if (isBatch(executable)) {
            // WinSW 直接 CreateProcess 不能启动 .cmd/.bat，交给 cmd.exe /c
            tag(sb, "executable", "cmd.exe");
            String rest = args.stream().map(WinswServiceManager::winArg).collect(Collectors.joining(" "));
            tag(sb, "arguments", ("/c " + winArg(executable) + (rest.isEmpty() ? "" : " " + rest)).strip());
        } else {
            tag(sb, "executable", executable);
            String rendered = args.stream().map(WinswServiceManager::winArg).collect(Collectors.joining(" "));
            if (!rendered.isEmpty()) {
                tag(sb, "arguments", rendered);
            }
        }
        if (spec.workDir() != null) {
            tag(sb, "workingdirectory", spec.workDir().replace('/', '\\'));
        }
        spec.env().forEach((k, v) -> sb.append("  <env name=\"").append(xml(k)).append("\" value=\"")
                .append(xml(v)).append("\"/>\n"));
        for (String dep : spec.after()) {
            tag(sb, "depend", dep);
        }
        tag(sb, "stoptimeout", spec.stopTimeout().toSeconds() + " sec");
        if (spec.restartOnFailure()) {
            sb.append("  <onfailure action=\"restart\" delay=\"5 sec\"/>\n");
        }
        tag(sb, "logpath", logDir.replace('/', '\\'));
        sb.append("  <log mode=\"roll-by-size\">\n");
        sb.append("    <sizeThreshold>10240</sizeThreshold>\n");
        sb.append("    <keepFiles>5</keepFiles>\n");
        sb.append("  </log>\n");
        sb.append("</service>\n");
        return sb.toString();
    }

    private static boolean isBatch(String executable) {
        String e = executable.toLowerCase(java.util.Locale.ROOT);
        return e.endsWith(".cmd") || e.endsWith(".bat");
    }

    private static String winArg(String arg) {
        if (ServiceSpec.isEnvExpansion(arg)) {
            return "%" + arg.substring(1) + "%";
        }
        if (arg.matches("[A-Za-z0-9_./:=,@+\\\\-]+")) {
            return arg;
        }
        return "\"" + arg.replace("\"", "\\\"") + "\"";
    }

    private static void tag(StringBuilder sb, String name, String value) {
        sb.append("  <").append(name).append('>').append(text(value)).append("</").append(name).append(">\n");
    }

    private static String text(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String xml(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}
