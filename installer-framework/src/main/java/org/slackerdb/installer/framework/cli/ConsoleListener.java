package org.slackerdb.installer.framework.cli;

import org.slackerdb.installer.framework.check.CheckOutcome;
import org.slackerdb.installer.framework.engine.ExecutionListener;
import org.slackerdb.installer.framework.engine.NodeReport;
import org.slackerdb.installer.framework.engine.RunPhase;
import org.slackerdb.installer.framework.engine.RunReport;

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
        out.println("  " + node.node() + "：已连接（" + node.platform().id() + "，" + node.privilege().label() + "）");
    }

    @Override
    public synchronized void nodeConnectFailed(String node, String error) {
        out.println("  " + node + "：连接失败 — " + error);
    }

    @Override
    public synchronized void checkOutcome(CheckOutcome o) {
        String mark = o.result().passed() ? "✓" : (o.blocking() ? "✗" : "!");
        if (!o.notable() && o.result().passed()) {
            out.println("  " + mark + " " + prefix(o.node()) + o.description() + "：" + o.result().actual());
            return;
        }
        out.println("  " + mark + " " + prefix(o.node()) + o.description() + " [" + o.statusLabel() + "]："
                + o.result().actual());
        if (o.result().hint() != null && !o.result().passed() && !o.ignored()) {
            out.println("      " + o.result().hint());
        }
    }

    @Override
    public synchronized void stepFinished(String node, int index, int total, String description, boolean ok,
                                          Duration elapsed) {
        out.printf("  %s[%d/%d] %s … %s（%.1fs）%n", prefix(node), index, total, description, ok ? "完成" : "失败",
                elapsed.toMillis() / 1000.0);
    }

    @Override
    public synchronized void log(String node, Level level, String line) {
        if (level != Level.INFO) {
            out.println("    " + prefix(node) + (level == Level.WARN ? "警告：" : "错误：") + line);
        }
    }

    @Override
    public synchronized void runFinished(RunReport report) {
        out.println();
        out.println(Reports.summary(report));
    }
}
