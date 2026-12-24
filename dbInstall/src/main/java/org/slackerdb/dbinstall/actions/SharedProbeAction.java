package org.slackerdb.dbinstall.actions;

import org.slackerdb.dbinstall.model.NodeLayout;
import org.slackerdb.dbinstall.model.SharedSettings;
import org.slackerdb.installer.ActionContext;
import org.slackerdb.installer.Host;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 共享存储与元数据库探针（检查项 {@code shared.probe}，设计第 10 节）：程序复制完成后，在每个节点上
 * <b>用安装好的 JDK + dbserver 里的 DuckDB + 离线扩展</b>执行 {@code probe/SharedProbe.java}：
 * 加载扩展 → 向共享存储写入并读回探针文件 → 连接 DuckLake 元数据库（按类型，见 SharedProbe.java）。走的就是 dbserver 的真实运行路径，
 * 所以安装器不需要 S3 SDK。失败时本节点回滚。
 */
public class SharedProbeAction extends DbAction {

    public static final String PROBE_RESOURCE = "probe/SharedProbe.java";

    @Override
    public void init() {
        setId("SharedProbe");
        setDisplayName(msg("action.probe.name"));
    }

    @Override
    public boolean isEnabled() {
        return operation().installsProgram() && isCluster();
    }

    @Override
    public void execute(ActionContext ctx) {
        NodeLayout l = layout(ctx);
        SharedSettings shared = shared();
        if (!ctx.exists(l.java())) {
            throw new IllegalStateException(msg("action.probe.noJava", l.java()));
        }
        String jar = Jars.server(ctx, l);
        String probe = l.path(".install/probe/SharedProbe.java");
        ctx.writeText(probe, resource(PROBE_RESOURCE));
        // 凭据不放在命令行上（节点上的 ps 能看到）：写进只有运行用户能读的文件，由 sh 读入环境变量后再启动 java，
        // 探针结束后删除
        Map<String, String> env = new LinkedHashMap<>(shared.storageEnv());
        if (shared.metaPassword() != null && !shared.metaPassword().isEmpty()) {
            env.put("SLACKERDB_PROBE_META_PASSWORD", shared.metaPassword());
        }
        String envFile = l.path(".install/probe/probe.env");
        StringBuilder sb = new StringBuilder();
        env.forEach((k, v) -> sb.append(k).append("='").append(v.replace("'", "'\\''")).append("'\n"));
        Host.ExecOutput out;
        if (ctx.isWindows()) {
            // Windows 没有 sh：生成一个 .cmd，把环境变量和 java 命令写进去，再用 cmd.exe 执行。
            String script = l.path(".install/probe/probe.cmd");
            StringBuilder cmd = new StringBuilder("@echo off\r\nchcp 65001 >NUL\r\n");
            env.forEach((k, v) -> cmd.append("set \"").append(k).append("=").append(cmdSet(v)).append("\"\r\n"));
            cmd.append(cmdQuote(l.java())).append(" -cp ").append(cmdQuote(jar))
                    .append(' ').append(cmdQuote(probe))
                    .append(' ').append(cmdQuote(l.extensionsDir()))
                    .append(' ').append(cmdQuote(shared.root()))
                    .append(' ').append(cmdQuote(shared.metaType().value()))
                    .append(' ').append(cmdQuote(shared.probeLocation()))
                    .append(' ').append(cmdQuote(ctx.node()))
                    .append(' ').append(cmdQuote(UUID.randomUUID().toString()))
                    .append("\r\nexit /b %ERRORLEVEL%\r\n");
            ctx.writeText(script, cmd.toString());
            try {
                out = ctx.tryExec("cmd.exe", "/c", script);
            } finally {
                ctx.delete(script);
            }
        } else {
            ctx.writeText(envFile, sb.toString());
            try {
                ctx.tryExec("chmod", "600", envFile);
                List<String> cmd = new ArrayList<>(List.of("sh", "-c", "set -a; . \"$0\"; set +a; exec \"$@\"", envFile));
                cmd.addAll(List.of(l.java(), "-cp", jar, probe, l.extensionsDir(), shared.root(),
                        shared.metaType().value(), shared.probeLocation(), ctx.node(), UUID.randomUUID().toString()));
                out = ctx.tryExec(cmd.toArray(String[]::new));
            } finally {
                ctx.delete(envFile);
            }
        }
        String text = (out.stdout() + "\n" + out.stderr()).trim();
        if (!out.ok() || !out.stdout().contains("PROBE_OK")) {
            throw new IllegalStateException(msg("action.probe.failed", ctx.node(), text));
        }
        ctx.log(msg("action.probe.ok", shared.root(), shared.isS3() ? "S3" : msg("storage.fs"),
                shared.metaType().value()));
    }

    public static String resource(String name) {
        try (InputStream in = SharedProbeAction.class.getClassLoader().getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException(name + " not found on classpath");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 节点名在探针文件名中的写法（与 SharedProbe.java 一致）。 */
    public static String probeFileName(String node) {
        return node.replaceAll("[^A-Za-z0-9_.-]", "_") + ".parquet";
    }

    /** .cmd 的 set "K=V" 值：% 要写成 %%，否则会被当变量展开。 */
    private static String cmdSet(String value) {
        return value == null ? "" : value.replace("%", "%%");
    }

    /** .cmd 的命令行参数：始终加引号，避免空格和 cmd 元字符。 */
    private static String cmdQuote(String value) {
        return "\"" + (value == null ? "" : value.replace("%", "%%").replace("\"", "\\\"")) + "\"";
    }
}
