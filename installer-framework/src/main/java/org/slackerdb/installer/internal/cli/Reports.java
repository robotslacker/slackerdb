package org.slackerdb.installer.internal.cli;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.engine.NodeReport;
import org.slackerdb.installer.internal.engine.RunReport;

/** 运行结束时的文本报告（终端输出与 Web 完成页的“复制”共用）。 */
public final class Reports {

    private Reports() {
    }

    public static String summary(RunReport report) {
        StringBuilder sb = new StringBuilder();
        sb.append(I18n.t("report.result", report.exitLabel(), report.exitCode())).append('\n');
        if (report.fatal() != null) {
            sb.append("  ").append(report.fatal()).append('\n');
        }
        for (NodeReport n : report.nodes()) {
            sb.append("  ").append(I18n.t("common.kv", n.node(), n.status().label()));
            if (n.error() != null) {
                sb.append(" — ").append(n.error());
            }
            sb.append('\n');
            if (n.remoteLogPath() != null) {
                sb.append("      ").append(I18n.t("report.nodeLog", n.remoteLogPath())).append('\n');
            }
        }
        if (!report.nodesWithPrivilegedScripts().isEmpty()) {
            sb.append('\n').append(I18n.t("report.privilegedHeader")).append('\n');
            for (NodeReport n : report.nodesWithPrivilegedScripts()) {
                sb.append("  ").append(I18n.t(n.platform() != null && n.platform().isWindows()
                        ? "report.runAsAdmin" : "report.runAsRoot", n.node(), n.privilegedScriptPath())).append('\n');
                for (String c : n.privilegedCommands()) {
                    sb.append("      ").append(c.replace("\n", "\n      ")).append('\n');
                }
            }
        }
        for (String w : report.warnings()) {
            sb.append(I18n.t("report.hint", w)).append('\n');
        }
        if (report.localLog() != null) {
            sb.append(I18n.t("report.localLog", report.localLog())).append('\n');
        }
        return sb.toString();
    }
}
