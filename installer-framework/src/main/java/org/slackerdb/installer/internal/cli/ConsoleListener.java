package org.slackerdb.installer.internal.cli;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.check.CheckOutcome;
import org.slackerdb.installer.internal.engine.ExecutionListener;
import org.slackerdb.installer.internal.engine.NodeReport;
import org.slackerdb.installer.internal.engine.RunPhase;
import org.slackerdb.installer.internal.engine.RunReport;

import java.io.PrintStream;
import java.time.Duration;

/** 终端输出：阶段、检查结论（只列未通过与 INFO）、步骤进度、警告与错误。 */
public class ConsoleListener implements ExecutionListener {

    private final PrintStream out;
    private final boolean multiNode;

    public ConsoleListener(PrintStream out, boolean multiNode) {
        this.out = out;
        this.multiNode = multiNode;
    }

    private String prefix(String node) {
        return multiNode && !"*".equals(node) ? "[" + node + "] " : "";
    }

    @Override
    public synchronized void phase(RunPhase phase) {
        if (phase != RunPhase.FINISH) {
            out.println();
            out.println("== " + phase.label());
        }
    }

    @Override
    public synchronized void nodeConnected(NodeReport node) {
        out.println("  " + I18n.t("console.connected", node.node(), node.platform().id(), node.privilege().label()));
    }

    @Override
    public synchronized void nodeConnectFailed(String node, String error) {
        out.println("  " + I18n.t("console.connectFailed", node, error));
    }

    @Override
    public synchronized void checkOutcome(CheckOutcome o) {
        String mark = o.result().passed() ? "✓" : (o.blocking() ? "✗" : "!");
        if (!o.notable() && o.result().passed()) {
            out.println("  " + mark + " " + prefix(o.node()) + I18n.t("common.kv", o.description(), o.result().actual()));
            return;
        }
        out.println("  " + mark + " " + prefix(o.node())
                + I18n.t("console.checkStatus", o.description(), o.statusLabel(), o.result().actual()));
        if (o.result().hint() != null && !o.result().passed() && !o.ignored()) {
            out.println("      " + o.result().hint());
        }
    }

    @Override
    public synchronized void stepFinished(String node, int index, int total, String description, boolean ok,
                                          Duration elapsed) {
        out.println("  " + prefix(node) + I18n.t("console.step", index, total, description,
                I18n.t(ok ? "console.done" : "console.failed"), String.format("%.1f", elapsed.toMillis() / 1000.0)));
    }

    @Override
    public synchronized void log(String node, Level level, String line) {
        if (level != Level.INFO) {
            out.println("    " + prefix(node) + I18n.t(level == Level.WARN ? "console.warn" : "console.error", line));
        }
    }

    @Override
    public synchronized void runFinished(RunReport report) {
        out.println();
        out.println(Reports.summary(report));
    }
}
