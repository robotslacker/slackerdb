package org.slackerdb.installer.internal.service;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.engine.NodeContext;
import org.slackerdb.installer.internal.journal.WritePolicy;
import org.slackerdb.installer.internal.step.StepContext;
import org.slackerdb.installer.internal.target.ExecResult;
import org.slackerdb.installer.internal.target.Platform;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * systemd（F-SVC-02）：unit 先生成到 {@code <installDir>/service/<name>.service}（普通权限），
 * 再以特权安装到 {@code /etc/systemd/system/}。服务以前台方式运行（{@code Type=simple}）。
 */
public class SystemdServiceManager implements ServiceManager {

    public static final String UNIT_DIR = "/etc/systemd/system";

    @Override
    public String id() {
        return "systemd";
    }

    @Override
    public boolean supports(Platform platform) {
        return platform.isLinux();
    }

    @Override
    public void install(StepContext ctx, ServiceSpec spec) {
        String user = spec.user() != null ? spec.user() : ctx.target().user();
        String envFile = ctx.installPath("service/" + spec.name() + ".env");
        String unitSrc = ctx.installPath("service/" + spec.name() + ".service");
        ctx.files().write(envFile, renderEnvFile(spec.env()), WritePolicy.OVERWRITE);
        ctx.files().write(unitSrc, renderUnit(spec, user, envFile), WritePolicy.OVERWRITE);
        String unit = UNIT_DIR + "/" + spec.name() + ".service";
        // 已经注册过的服务（重复安装、修改配置）只是更新：失败回滚时不能把它注销
        boolean installedBefore = ctx.target().exists(unit);
        boolean done = ctx.privileged(I18n.t("service.systemd.install", spec.name()),
                List.of("install", "-m", "0644", unitSrc, unit));
        ctx.privileged(I18n.t("service.systemd.reload"), List.of("systemctl", "daemon-reload"));
        ctx.privileged(I18n.t("service.systemd.enable", spec.name()), List.of("systemctl", "enable", spec.name()));
        ctx.journal().knownService(spec.name(), id());
        if (done && !installedBefore) {
            ctx.journal().registeredService(spec.name(), id());
        }
    }

    @Override
    public void uninstall(StepContext ctx, String name) {
        ctx.privilegedShell(I18n.t("service.systemd.disable", name),
                "systemctl disable --now " + name + " >/dev/null 2>&1 || true");
        ctx.privilegedShell(I18n.t("service.systemd.remove", name),
                "rm -f " + UNIT_DIR + "/" + name + ".service && systemctl daemon-reload");
    }

    @Override
    public void start(StepContext ctx, String name) {
        ctx.privileged(I18n.t("service.startName", name), List.of("systemctl", "restart", name));
    }

    @Override
    public void stop(StepContext ctx, String name) {
        ctx.privilegedShell(I18n.t("service.stopName", name), "systemctl stop " + name + " >/dev/null 2>&1 || true");
    }

    @Override
    public ServiceStatus status(NodeContext ctx, String name) {
        ExecResult exists = ctx.target().execShell("systemctl list-unit-files " + name + ".service --no-legend 2>/dev/null"
                + " | grep -q " + name, Duration.ofSeconds(20));
        if (!exists.ok()) {
            return ServiceStatus.NOT_INSTALLED;
        }
        String state = ctx.target().exec(List.of("systemctl", "is-active", name), Duration.ofSeconds(20)).firstLine();
        return switch (state) {
            case "active", "activating", "reloading" -> ServiceStatus.RUNNING;
            case "inactive", "deactivating" -> ServiceStatus.STOPPED;
            case "failed" -> ServiceStatus.FAILED;
            default -> ServiceStatus.UNKNOWN;
        };
    }

    @Override
    public String recentLog(NodeContext ctx, String name, int lines) {
        ExecResult r = ctx.target().exec(List.of("journalctl", "-u", name, "-n", Integer.toString(lines),
                "--no-pager"), Duration.ofSeconds(20));
        return r.ok() ? r.out() : "";
    }

    static String renderEnvFile(Map<String, String> env) {
        StringBuilder sb = new StringBuilder(I18n.t("service.generatedComment"));
        env.forEach((k, v) -> sb.append(k).append('=').append(quoteEnv(v)).append('\n'));
        return sb.toString();
    }

    private static String quoteEnv(String v) {
        if (v == null) {
            return "";
        }
        if (v.matches("[A-Za-z0-9_./:=,@%+-]*")) {
            return v;
        }
        return "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    public static String renderUnit(ServiceSpec spec, String user, String envFile) {
        String deps = spec.after().stream().map(s -> s.endsWith(".service") ? s : s + ".service")
                .collect(Collectors.joining(" "));
        StringBuilder sb = new StringBuilder();
        sb.append(I18n.t("service.generatedComment"));
        sb.append("[Unit]\n");
        sb.append("Description=").append(spec.description()).append('\n');
        sb.append("After=network-online.target").append(deps.isEmpty() ? "" : " " + deps).append('\n');
        sb.append("Wants=network-online.target").append(deps.isEmpty() ? "" : " " + deps).append('\n');
        sb.append('\n');
        sb.append("[Service]\n");
        sb.append("Type=simple\n");
        if (user != null && !user.equals("root")) {
            sb.append("User=").append(user).append('\n');
        }
        if (spec.workDir() != null) {
            sb.append("WorkingDirectory=").append(spec.workDir()).append('\n');
        }
        sb.append("EnvironmentFile=-").append(envFile).append('\n');
        sb.append("ExecStart=").append(spec.command().stream().map(SystemdServiceManager::quoteArg)
                .collect(Collectors.joining(" "))).append('\n');
        if (spec.restartOnFailure()) {
            sb.append("Restart=on-failure\n");
            sb.append("RestartSec=5\n");
        }
        sb.append("TimeoutStopSec=").append(spec.stopTimeout().toSeconds()).append('\n');
        // JVM 收到 SIGTERM 正常退出时退出码为 143
        sb.append("SuccessExitStatus=143\n");
        if (spec.limitNofile() > 0) {
            sb.append("LimitNOFILE=").append(spec.limitNofile()).append('\n');
        }
        sb.append('\n');
        sb.append("[Install]\n");
        sb.append("WantedBy=multi-user.target\n");
        return sb.toString();
    }

    static String quoteArg(String arg) {
        if (ServiceSpec.isEnvExpansion(arg)) {
            return arg;
        }
        String escaped = arg.replace("$", "$$").replace("%", "%%");
        if (escaped.matches("[A-Za-z0-9_./:=,@+$%-]+")) {
            return escaped;
        }
        return "\"" + escaped.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
