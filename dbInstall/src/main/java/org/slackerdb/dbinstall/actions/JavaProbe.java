package org.slackerdb.dbinstall.actions;

import org.slackerdb.dbinstall.model.NodeLayout;
import org.slackerdb.installer.ActionContext;
import org.slackerdb.installer.Host;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 在节点上用安装好的 JDK 执行一个单文件 Java 程序（classpath 资源）。 */
final class JavaProbe {

    private JavaProbe() {
    }

    /**
     * @param classpath 可以为 null
     * @param env       凭据等不能出现在命令行上的值（节点上的 ps 能看到）：写进只有运行用户能读的文件，由脚本读入环境变量后
     *                  再启动 java，结束后删除
     */
    static Host.ExecOutput run(ActionContext ctx, NodeLayout l, String resource, String classpath, Map<String, String> env,
                               String... args) {
        String source = l.path(".install/probe/" + resource.substring(resource.lastIndexOf('/') + 1));
        ctx.writeText(source, SharedProbeAction.resource(resource));
        List<String> java = new ArrayList<>(List.of(l.java()));
        if (classpath != null) {
            java.addAll(List.of("-cp", classpath));
        }
        java.add(source);
        java.addAll(List.of(args));
        if (ctx.isWindows()) {
            // Windows 没有 sh：生成一个 .cmd，把环境变量和 java 命令写进去，再用 cmd.exe 执行。
            String script = l.path(".install/probe/probe.cmd");
            StringBuilder cmd = new StringBuilder("@echo off\r\nchcp 65001 >NUL\r\n");
            env.forEach((k, v) -> cmd.append("set \"").append(k).append("=").append(cmdSet(v)).append("\"\r\n"));
            cmd.append(String.join(" ", java.stream().map(JavaProbe::cmdQuote).toList()))
                    .append("\r\nexit /b %ERRORLEVEL%\r\n");
            ctx.writeText(script, cmd.toString());
            try {
                return ctx.tryExec("cmd.exe", "/c", script);
            } finally {
                ctx.delete(script);
            }
        }
        String envFile = l.path(".install/probe/probe.env");
        StringBuilder sb = new StringBuilder();
        env.forEach((k, v) -> sb.append(k).append("='").append(v.replace("'", "'\\''")).append("'\n"));
        InstanceOps.writePrivate(ctx, envFile, sb.toString());
        try {
            List<String> cmd = new ArrayList<>(List.of("sh", "-c", "set -a; . \"$0\"; set +a; exec \"$@\"", envFile));
            cmd.addAll(java);
            return ctx.tryExec(cmd.toArray(String[]::new));
        } finally {
            ctx.delete(envFile);
        }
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
