package org.slackerdb.installer.framework.testing;

import org.slackerdb.installer.framework.check.CheckOutcome;
import org.slackerdb.installer.framework.engine.NodeReport;
import org.slackerdb.installer.framework.engine.RunReport;

import java.util.List;

/** 一次测试执行的结果。 */
public final class TestRun {

    private final ActionTester tester;
    private final RunReport report;

    TestRun(ActionTester tester, RunReport report) {
        this.tester = tester;
        this.report = report;
    }

    public RunReport report() {
        return report;
    }

    public int exitCode() {
        return report.exitCode();
    }

    public NodeReport node(String name) {
        return report.node(name);
    }

    /** 未通过（且未豁免）的检查。 */
    public List<CheckOutcome> failedChecks() {
        return report.allChecks().stream().filter(o -> !o.result().passed() && !o.ignored()).toList();
    }

    public boolean checkFailed(String checkId) {
        return failedChecks().stream().anyMatch(o -> o.checkId().equals(checkId));
    }

    /** 节点上记录的特权命令（权限为 ROOT 时）。 */
    public List<String> privilegedCommands(String node) {
        return tester.target(node).privilegedCommands();
    }

    /** 节点的 root 脚本命令（权限为 USER 时）。 */
    public List<String> rootScript(String node) {
        return report.node(node).privilegedCommands();
    }

    public boolean exists(String relative) {
        return tester.exists(relative);
    }

    public String read(String relative) {
        return tester.read(relative);
    }

    /** 某节点的日志（最后 500 行）。 */
    public String log(String node) {
        return String.join("\n", report.node(node).logTail());
    }

    @Override
    public String toString() {
        return "exit=" + exitCode() + " " + report.nodes().stream().map(n -> n.node() + ":" + n.status()
                + (n.error() == null ? "" : "(" + n.error() + ")")).toList();
    }
}
