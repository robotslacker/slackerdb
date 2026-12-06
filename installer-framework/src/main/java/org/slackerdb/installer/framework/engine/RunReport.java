package org.slackerdb.installer.framework.engine;

import org.slackerdb.installer.framework.check.CheckOutcome;
import org.slackerdb.installer.framework.response.ActionSpec;
import org.slackerdb.installer.framework.response.ValidationErrors;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一次运行的报告（F-RUN-05 的退出码在这里）。
 *
 * <ul>
 *   <li>0：成功（预演时表示检查通过）</li>
 *   <li>1：校验或检查未通过（未改动任何节点）</li>
 *   <li>2：执行失败（失败节点已回滚）</li>
 *   <li>3：部分节点失败</li>
 * </ul>
 */
public final class RunReport {

    public static final int OK = 0;
    public static final int NOT_STARTED = 1;
    public static final int FAILED = 2;
    public static final int PARTIAL = 3;

    private final String action;
    private final boolean dryRun;
    private final Instant startedAt = Instant.now();
    private volatile Instant finishedAt;
    private volatile int exitCode = -1;
    private volatile RunPhase phase = RunPhase.VALIDATE;
    private volatile ValidationErrors validation = new ValidationErrors();
    private final Map<String, NodeReport> nodes = new LinkedHashMap<>();
    private final List<CheckOutcome> clusterChecks = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();
    private volatile Map<String, List<String>> plan = Map.of();
    private volatile Path localLog;
    private volatile ActionSpec updatedSpec;
    private volatile Path updatedSpecFile;
    private volatile String fatal;

    public RunReport(String action, boolean dryRun) {
        this.action = action;
        this.dryRun = dryRun;
    }

    public String action() {
        return action;
    }

    public boolean dryRun() {
        return dryRun;
    }

    public Instant startedAt() {
        return startedAt;
    }

    public Instant finishedAt() {
        return finishedAt;
    }

    public boolean finished() {
        return finishedAt != null;
    }

    public int exitCode() {
        return exitCode;
    }

    void finish(int code) {
        this.exitCode = code;
        this.finishedAt = Instant.now();
        this.phase = RunPhase.FINISH;
    }

    public RunPhase phase() {
        return phase;
    }

    void phase(RunPhase p) {
        this.phase = p;
    }

    public ValidationErrors validation() {
        return validation;
    }

    void validation(ValidationErrors v) {
        this.validation = v;
    }

    public synchronized Collection<NodeReport> nodes() {
        return List.copyOf(nodes.values());
    }

    public synchronized NodeReport node(String name) {
        return nodes.computeIfAbsent(name, NodeReport::new);
    }

    public synchronized List<CheckOutcome> clusterChecks() {
        return List.copyOf(clusterChecks);
    }

    synchronized void addClusterCheck(CheckOutcome o) {
        clusterChecks.add(o);
    }

    /** 全部检查结果（各节点 + 集群级）。 */
    public synchronized List<CheckOutcome> allChecks() {
        List<CheckOutcome> out = new ArrayList<>();
        for (NodeReport n : nodes.values()) {
            out.addAll(n.checks());
        }
        out.addAll(clusterChecks);
        return out;
    }

    public synchronized List<String> warnings() {
        return List.copyOf(warnings);
    }

    synchronized void warn(String w) {
        warnings.add(w);
    }

    public Map<String, List<String>> plan() {
        return plan;
    }

    void plan(Map<String, List<String>> p) {
        this.plan = p;
    }

    public Path localLog() {
        return localLog;
    }

    void localLog(Path p) {
        this.localLog = p;
    }

    /** 动作返回的更新后模型（加减节点后），可能为 null。 */
    public ActionSpec updatedSpec() {
        return updatedSpec;
    }

    void updatedSpec(ActionSpec s) {
        this.updatedSpec = s;
    }

    public Path updatedSpecFile() {
        return updatedSpecFile;
    }

    public void updatedSpecFile(Path p) {
        this.updatedSpecFile = p;
    }

    /** 整体性错误（计划生成失败等）。 */
    public String fatal() {
        return fatal;
    }

    void fatal(String f) {
        this.fatal = f;
    }

    public long succeededCount() {
        return nodes().stream().filter(n -> n.status() == NodeStatus.SUCCEEDED).count();
    }

    /** 有待用户以 root 执行的脚本的节点。 */
    public List<NodeReport> nodesWithPrivilegedScripts() {
        return nodes().stream().filter(n -> n.privilegedScriptPath() != null).toList();
    }

    public String exitLabel() {
        return switch (exitCode) {
            case OK -> dryRun ? "预演通过" : "成功";
            case NOT_STARTED -> "未执行（校验或检查未通过）";
            case FAILED -> "失败（已回滚）";
            case PARTIAL -> "部分节点失败";
            default -> "进行中";
        };
    }
}
