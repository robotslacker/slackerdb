package org.slackerdb.installer.testing;

import org.slackerdb.installer.internal.check.CheckOutcome;
import org.slackerdb.installer.internal.engine.NodeReport;
import org.slackerdb.installer.internal.engine.NodeStatus;
import org.slackerdb.installer.internal.engine.RunReport;

import java.util.List;

/** 一次测试执行的结果。 */
public final class TestRun {

    private final InstallerTester tester;
    private final int exitCode;
    private final String output;
    private final RunReport report;
    private final String updatedResponse;

    TestRun(InstallerTester tester, int exitCode, String output, RunReport report, String updatedResponse) {
        this.tester = tester;
        this.exitCode = exitCode;
        this.output = output;
        this.report = report;
        this.updatedResponse = updatedResponse;
    }

    /**
     * 执行后更新了的响应文件（终端模式会写成 {@code <原名>.new.yaml}）；变量没有变化时为 null。
     */
    public String updatedResponse() {
        return updatedResponse;
    }

    /** 0 成功；1 校验或检查未通过（未做改动）；2 失败（已回滚）；3 部分节点失败。 */
    public int exitCode() {
        return exitCode;
    }

    /** 终端输出（与 install.sh -f 看到的一样）。 */
    public String output() {
        return output;
    }

    /** 引擎报告；页面校验没通过时为 null。 */
    public RunReport report() {
        return report;
    }

    /** 节点结果：{@code succeeded}、{@code failed} …… */
    public String nodeStatus(String node) {
        NodeReport n = report == null ? null : report.node(node);
        return n == null ? null : n.status().name().toLowerCase();
    }

    public boolean nodeSucceeded(String node) {
        NodeReport n = report == null ? null : report.node(node);
        return n != null && n.status() == NodeStatus.SUCCEEDED;
    }

    /** 某项检查（按 id）没有通过。 */
    public boolean checkFailed(String checkId) {
        return report != null && report.allChecks().stream()
                .anyMatch(o -> o.checkId().equals(checkId) && !o.result().passed());
    }

    public List<CheckOutcome> failedChecks() {
        return report == null ? List.of() : report.allChecks().stream().filter(o -> !o.result().passed()).toList();
    }

    /** 已执行的特权命令（有 root 权限时），按顺序。 */
    public List<String> privilegedCommands(String node) {
        return tester.target(node).privilegedCommands();
    }

    /** 写入 root 脚本的命令（没有 root 权限时）。 */
    public List<String> rootScript(String node) {
        NodeReport n = report == null ? null : report.node(node);
        return n == null ? List.of() : n.privilegedCommands();
    }

    public String rootScriptPath(String node) {
        NodeReport n = report == null ? null : report.node(node);
        return n == null ? null : n.privilegedScriptPath();
    }

    /** 临时目录下的文件是否存在 / 内容。 */
    public boolean exists(String relative) {
        return tester.exists(relative);
    }

    public String read(String relative) {
        return tester.read(relative);
    }

    @Override
    public String toString() {
        return "exit=" + exitCode + "\n" + output;
    }
}
