package org.slackerdb.installer.framework.cli;

import org.slackerdb.installer.framework.engine.NodeReport;
import org.slackerdb.installer.framework.engine.RunReport;

/** 运行结束时的文本报告（终端输出与 Web 完成页的“复制”共用）。 */
public final class Reports {

    private Reports() {
    }

    public static String summary(RunReport report) {
        StringBuilder sb = new StringBuilder();
        sb.append("== 结果：").append(report.exitLabel()).append("（退出码 ").append(report.exitCode()).append("）\n");
        if (report.fatal() != null) {
            sb.append("  ").append(report.fatal()).append('\n');
        }
        for (NodeReport n : report.nodes()) {
            sb.append("  ").append(n.node()).append("：").append(n.status().label());
            if (n.error() != null) {
                sb.append(" — ").append(n.error());
            }
            sb.append('\n');
            if (n.remoteLogPath() != null) {
                sb.append("      节点日志：").append(n.remoteLogPath()).append('\n');
            }
        }
        if (!report.nodesWithPrivilegedScripts().isEmpty()) {
            sb.append("\n需要以 root/管理员执行的操作（安装程序没有相应权限，已生成脚本，可重复执行）：\n");
            for (NodeReport n : report.nodesWithPrivilegedScripts()) {
                sb.append("  ").append(n.node()).append("：").append(n.platform() != null && n.platform().isWindows()
                        ? "以管理员身份运行 " : "sudo sh ").append(n.privilegedScriptPath()).append('\n');
                for (String c : n.privilegedCommands()) {
                    sb.append("      ").append(c.replace("\n", "\n      ")).append('\n');
                }
            }
        }
        for (String w : report.warnings()) {
            sb.append("提示：").append(w).append('\n');
        }
        if (report.updatedSpecFile() != null) {
            sb.append("已生成更新后的响应文件：").append(report.updatedSpecFile())
                    .append("（以后加减节点、管理数据库请使用它）\n");
        }
        if (report.localLog() != null) {
            sb.append("本机日志：").append(report.localLog()).append('\n');
        }
        return sb.toString();
    }
}
