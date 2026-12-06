package org.slackerdb.installer.framework.engine;

import org.slackerdb.installer.framework.check.CheckOutcome;
import org.slackerdb.installer.framework.target.Platform;
import org.slackerdb.installer.framework.target.Privilege;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/** 单个节点的执行情况。执行期间会被引擎更新，界面可随时读取。 */
public final class NodeReport {

    private static final int TAIL = 500;

    private final String node;
    private volatile NodeStatus status = NodeStatus.PENDING;
    private volatile Platform platform;
    private volatile Privilege privilege;
    private final List<CheckOutcome> checks = new ArrayList<>();
    private volatile int stepsTotal;
    private volatile int stepsDone;
    private volatile String currentStep;
    private volatile String error;
    private volatile String privilegedScriptPath;
    private final List<String> privilegedCommands = new ArrayList<>();
    private volatile String remoteLogPath;
    private final Deque<String> logTail = new ArrayDeque<>();
    private volatile Duration elapsed = Duration.ZERO;

    public NodeReport(String node) {
        this.node = node;
    }

    public String node() {
        return node;
    }

    public NodeStatus status() {
        return status;
    }

    void status(NodeStatus s) {
        this.status = s;
    }

    public Platform platform() {
        return platform;
    }

    public Privilege privilege() {
        return privilege;
    }

    void connected(Platform p, Privilege pr) {
        this.platform = p;
        this.privilege = pr;
    }

    public synchronized List<CheckOutcome> checks() {
        return List.copyOf(checks);
    }

    synchronized void addCheck(CheckOutcome o) {
        checks.add(o);
    }

    public int stepsTotal() {
        return stepsTotal;
    }

    public int stepsDone() {
        return stepsDone;
    }

    void steps(int done, int total, String current) {
        this.stepsDone = done;
        this.stepsTotal = total;
        this.currentStep = current;
    }

    public String currentStep() {
        return currentStep;
    }

    public String error() {
        return error;
    }

    void error(String e) {
        this.error = e;
    }

    public String privilegedScriptPath() {
        return privilegedScriptPath;
    }

    public synchronized List<String> privilegedCommands() {
        return List.copyOf(privilegedCommands);
    }

    synchronized void privilegedScript(String path, List<String> commands) {
        this.privilegedScriptPath = path;
        privilegedCommands.clear();
        privilegedCommands.addAll(commands);
    }

    public String remoteLogPath() {
        return remoteLogPath;
    }

    void remoteLogPath(String p) {
        this.remoteLogPath = p;
    }

    public synchronized List<String> logTail() {
        return List.copyOf(logTail);
    }

    synchronized void appendLog(String line) {
        logTail.addLast(line);
        while (logTail.size() > TAIL) {
            logTail.removeFirst();
        }
    }

    public Duration elapsed() {
        return elapsed;
    }

    void elapsed(Duration d) {
        this.elapsed = d;
    }
}
