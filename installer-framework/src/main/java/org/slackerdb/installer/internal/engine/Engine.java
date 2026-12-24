package org.slackerdb.installer.internal.engine;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.InstallerRuntime;
import org.slackerdb.installer.internal.check.Check;
import org.slackerdb.installer.internal.check.CheckContext;
import org.slackerdb.installer.internal.check.CheckOutcome;
import org.slackerdb.installer.internal.check.CheckResult;
import org.slackerdb.installer.internal.check.Checks;
import org.slackerdb.installer.internal.check.ClusterCheck;
import org.slackerdb.installer.internal.check.Phase;
import org.slackerdb.installer.internal.check.Severity;
import org.slackerdb.installer.internal.journal.Journal;
import org.slackerdb.installer.internal.response.ActionSpec;
import org.slackerdb.installer.internal.response.ChecksSpec;
import org.slackerdb.installer.internal.response.FieldError;
import org.slackerdb.installer.internal.response.ValidationErrors;
import org.slackerdb.installer.internal.service.ServiceManager;
import org.slackerdb.installer.internal.step.Step;
import org.slackerdb.installer.internal.step.StepContext;
import org.slackerdb.installer.internal.step.StepException;
import org.slackerdb.installer.internal.target.Target;
import org.slackerdb.installer.internal.target.TargetPaths;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * 执行引擎（F-ENG-01..08）。阶段固定：
 * 校验 → 计划 → 连接全部节点 → 全部节点安装前检查 → 执行（按并行度）→ 安装后检查 → root 脚本汇总 → 报告。
 *
 * <p>任何节点连接失败或安装前检查阻断时，不改动任何节点（退出码 1）。执行中某节点失败只回滚该节点，
 * 其他节点继续（退出码 2 或 3）。</p>
 */
public final class Engine {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");

    /** 节点上记录数据路径的文件（相对安装目录），删除程序目录时据此保留数据。 */
    public static final String DATA_PATHS_FILE = ".install/data-paths";

    /** 节点上记录已注册服务的文件（相对安装目录），卸载时据此注销服务；每行 {@code 服务名 托管方式}。 */
    public static final String SERVICES_FILE = ".install/services";

    /** 已注册的服务：名称与托管方式 id。 */
    public record ServiceRef(String name, String managerId) {
    }

    private final InstallerRuntime runtime;

    public Engine(InstallerRuntime runtime) {
        this.runtime = runtime;
    }

    /** 生成计划（附带框架自动加入的检查）；摘要页与预演使用。 */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public Plan plan(Action<?> action, ActionSpec spec) {
        PlanContext pctx = new PlanContext(runtime, spec);
        Plan plan = ((Action) action).plan(spec, pctx);
        List<Check> auto = new ArrayList<>();
        auto.add(Checks.platform());
        auto.add(Checks.privilege());
                return plan.withChecks(auto, true);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public RunReport run(Action<?> action, ActionSpec spec, RunOptions options) {
        String stamp = LocalDateTime.now().format(STAMP);
        RunReport report = new RunReport(action.name(), options.dryRun());
        List<ExecutionListener> all = new ArrayList<>(runtime.listeners());
        all.addAll(options.listeners());
        Redactor redactor = new Redactor(spec.secretValues(runtime.env()));
        LocalLog localLog = LocalLog.open(runtime.logsDir(), action.name() + "-" + stamp + ".log", redactor);
        report.localLog(localLog.path());
        all.add(localLog);
        ExecutionListener listener = new Listeners(all);
        listener.runStarted(report);

        // 1. 校验
        enter(report, listener, RunPhase.VALIDATE);
        ValidationErrors errors = new ValidationErrors();
        ((Action) action).validate(spec, errors);
        Plan planned = null;
        if (errors.isEmpty()) {
            enter(report, listener, RunPhase.PLAN);
            try {
                planned = plan(action, spec);
            } catch (RuntimeException e) {
                report.fatal(I18n.t("web.plan.failed", e.getMessage()));
            }
        }
        if (planned != null) {
            errors.addAll(validateOverrides(spec, planned, report));
        }
        report.validation(errors);
        if (!errors.isEmpty() || planned == null) {
            if (!errors.isEmpty()) {
                listener.log("*", ExecutionListener.Level.ERROR, I18n.t("engine.invalidResponse", errors.render("  ")));
            } else {
                listener.log("*", ExecutionListener.Level.ERROR, report.fatal());
            }
            return finish(report, listener, localLog, RunReport.NOT_STARTED);
        }
        final Plan plan = planned;
        PlanContext pctx = new PlanContext(runtime, spec);
        report.plan(plan.describe(pctx));
        List<String> nodes = plan.nodes(spec.getDeployment());
        for (String n : nodes) {
            report.node(n);
        }

        Map<String, Target> targets = new LinkedHashMap<>();
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, Math.min(nodes.size(),
                spec.getDeployment().parallelism())), r -> {
            Thread t = new Thread(r, "installer-node");
            t.setDaemon(true);
            return t;
        });
        try {
            // 2. 连接
            enter(report, listener, RunPhase.CONNECT);
            boolean connectFailed = false;
            Map<String, Future<Target>> conns = new LinkedHashMap<>();
            for (String n : nodes) {
                conns.put(n, pool.submit(() -> runtime.connector().connect(n, spec.getDeployment())));
            }
            for (Map.Entry<String, Future<Target>> e : conns.entrySet()) {
                NodeReport nr = report.node(e.getKey());
                try {
                    Target t = e.getValue().get();
                    targets.put(e.getKey(), t);
                    nr.connected(t.platform(), t.privilege());
                    listener.nodeConnected(nr);
                } catch (Exception ex) {
                    connectFailed = true;
                    String msg = redactor.apply(rootMessage(ex));
                    nr.status(NodeStatus.CONNECT_FAILED);
                    nr.error(msg);
                    listener.nodeConnectFailed(e.getKey(), msg);
                }
            }
            if (connectFailed) {
                markRemaining(report, NodeStatus.SKIPPED);
                return finish(report, listener, localLog, RunReport.NOT_STARTED);
            }

            // 3. 安装前检查
            enter(report, listener, RunPhase.PRECHECK);
            ChecksSpec overrides = spec.getChecks();
            Map<String, Future<Boolean>> checks = new LinkedHashMap<>();
            for (String n : nodes) {
                Target t = targets.get(n);
                NodeLogger log = new NodeLogger(n, listener, report.node(n), redactor);
                checks.put(n, pool.submit(() -> runChecks(plan.checks(Phase.PRE), spec, t, log, Phase.PRE,
                        overrides, report.node(n), listener)));
            }
            boolean blocked = false;
            for (Map.Entry<String, Future<Boolean>> e : checks.entrySet()) {
                boolean ok = get(e.getValue());
                report.node(e.getKey()).status(ok ? NodeStatus.CHECKED : NodeStatus.CHECK_FAILED);
                blocked |= !ok;
            }
            blocked |= !runClusterChecks(plan, Phase.PRE, targets, overrides, report, listener);
            if (blocked) {
                markRemaining(report, NodeStatus.SKIPPED);
                return finish(report, listener, localLog, RunReport.NOT_STARTED);
            }
            if (options.dryRun()) {
                return finish(report, listener, localLog, RunReport.OK);
            }
            if (options.abort().requested()) {
                markRemaining(report, NodeStatus.SKIPPED);
                return finish(report, listener, localLog, RunReport.NOT_STARTED);
            }

            // 4. 执行（含安装后检查）
            enter(report, listener, RunPhase.EXECUTE);
            runNodes(nodes.stream().map(n -> new NodeRun(plan, pctx, spec, targets.get(n), report.node(n), listener,
                    redactor, options, stamp)).toList(), pool);
            List<String> okNodes = report.nodes().stream().filter(r -> r.status() == NodeStatus.SUCCEEDED)
                    .map(NodeReport::node).toList();
            if (!okNodes.isEmpty() && !plan.clusterChecks().stream().filter(c -> c.phase() == Phase.POST).toList().isEmpty()) {
                enter(report, listener, RunPhase.POSTCHECK);
                Map<String, Target> okTargets = new LinkedHashMap<>();
                okNodes.forEach(n -> okTargets.put(n, targets.get(n)));
                if (!runClusterChecks(plan, Phase.POST, okTargets, overrides, report, listener)) {
                    report.warn(I18n.t("engine.clusterPostcheckFailed"));
                }
            }

            long ok = report.succeededCount();
            int code = ok == nodes.size() ? RunReport.OK : (ok == 0 ? RunReport.FAILED : RunReport.PARTIAL);
            return finish(report, listener, localLog, code);
        } finally {
            pool.shutdownNow();
            for (Target t : targets.values()) {
                try {
                    t.close();
                } catch (RuntimeException ignored) {
                    // 关闭失败不影响结果
                }
            }
        }
    }

    // ------------------------------------------------------------------ 校验

    /** 豁免只对 WARN 级检查有效；豁免 ERROR 级检查视为响应文件错误，未知 id 给出提示。 */
    private ValidationErrors validateOverrides(ActionSpec spec, Plan plan, RunReport report) {
        ValidationErrors errors = new ValidationErrors();
        ChecksSpec cs = spec.getChecks();
        if (cs == null || cs.getOverride() == null) {
            return errors;
        }
        Map<String, Severity> known = new LinkedHashMap<>();
        for (Check c : plan.checks()) {
            known.merge(c.id(), c.severity(), (a, b) -> a.ordinal() <= b.ordinal() ? a : b);
        }
        for (ClusterCheck c : plan.clusterChecks()) {
            known.merge(c.id(), c.severity(), (a, b) -> a.ordinal() <= b.ordinal() ? a : b);
        }
        for (Map.Entry<String, String> e : cs.getOverride().entrySet()) {
            String path = "checks.override." + e.getKey();
            if (!ChecksSpec.IGNORE.equalsIgnoreCase(e.getValue())) {
                errors.add(path, I18n.t("engine.overrideValue", ChecksSpec.IGNORE), FieldError.Kind.FORMAT);
            } else if (!known.containsKey(e.getKey())) {
                report.warn(I18n.t("engine.overrideUnknown", path));
            } else if (known.get(e.getKey()) == Severity.ERROR) {
                errors.add(path, I18n.t("engine.overrideError", e.getKey()), FieldError.Kind.FORMAT);
            }
        }
        return errors;
    }

    // ------------------------------------------------------------------ 检查

    private boolean runChecks(List<Check> checks, ActionSpec spec, Target target, NodeLog log, Phase phase,
                              ChecksSpec overrides, NodeReport nr, ExecutionListener listener) {
        CheckContext ctx = new CheckContext(runtime, spec, target, log, phase);
        boolean ok = true;
        for (Check c : checks) {
            boolean applies;
            try {
                applies = c.appliesTo(ctx);
            } catch (RuntimeException e) {
                applies = true;
            }
            if (!applies) {
                continue;
            }
            CheckResult r;
            try {
                r = c.run(ctx);
                if (r == null) {
                    r = CheckResult.fail(I18n.t("engine.checkNoResult"), null);
                }
            } catch (RuntimeException e) {
                r = CheckResult.fail(I18n.t("engine.checkError", rootMessage(e)), null);
            }
            boolean ignored = !r.passed() && c.severity() == Severity.WARN && overrides != null
                    && overrides.isIgnored(c.id());
            CheckOutcome o = new CheckOutcome(target.name(), c.id(), c.description(), phase, c.severity(), r, ignored);
            nr.addCheck(o);
            listener.checkOutcome(o);
            ok &= !o.blocking();
        }
        return ok;
    }

    private boolean runClusterChecks(Plan plan, Phase phase, Map<String, Target> targets, ChecksSpec overrides,
                                     RunReport report, ExecutionListener listener) {
        boolean ok = true;
        for (ClusterCheck c : plan.clusterChecks()) {
            if (c.phase() != phase || (c.needsMultipleNodes() && targets.size() < 2)) {
                continue;
            }
            List<Map.Entry<String, CheckResult>> results;
            try {
                results = c.run(targets);
            } catch (RuntimeException e) {
                results = List.of(Map.entry("*", CheckResult.fail(I18n.t("engine.checkError", rootMessage(e)), null)));
            }
            for (Map.Entry<String, CheckResult> r : results) {
                boolean ignored = !r.getValue().passed() && c.severity() == Severity.WARN && overrides != null
                        && overrides.isIgnored(c.id());
                CheckOutcome o = new CheckOutcome(r.getKey(), c.id(), c.description(), phase, c.severity(),
                        r.getValue(), ignored);
                report.addClusterCheck(o);
                listener.checkOutcome(o);
                ok &= !o.blocking();
            }
        }
        return ok;
    }

    // ------------------------------------------------------------------ 执行

    /**
     * 各节点并行执行。遇到需要等待全部节点的步骤（{@link Step#waitsForAllNodes()}）时分段：全部节点完成前一段后再开始下一段；
     * 有节点失败时其余节点也不再继续。分段提交，所以并行度小于节点数时也不会互相等死。
     */
    private void runNodes(List<NodeRun> runs, ExecutorService pool) {
        List<NodeRun> active = new ArrayList<>(runs);
        while (!active.isEmpty()) {
            Map<NodeRun, Future<Boolean>> segment = new LinkedHashMap<>();
            for (NodeRun r : active) {
                segment.put(r, pool.submit(r::runSegment));
            }
            active.clear();
            for (Map.Entry<NodeRun, Future<Boolean>> e : segment.entrySet()) {
                if (get(e.getValue())) {
                    active.add(e.getKey());
                }
            }
            List<String> failed = runs.stream().filter(r -> r.failure != null).map(r -> r.node).toList();
            if (!failed.isEmpty() && !active.isEmpty()) {
                List<Future<?>> stops = new ArrayList<>();
                for (NodeRun r : active) {
                    stops.add(pool.submit(() -> r.stop(I18n.t("engine.otherNodeFailed", String.join(", ", failed)))));
                }
                stops.forEach(Engine::get);
                return;
            }
        }
    }

    /** 一个节点的执行过程；可以在等待其他节点时暂停。 */
    private final class NodeRun {
        private final Plan plan;
        private final PlanContext pctx;
        private final ActionSpec spec;
        private final Target target;
        private final NodeReport nr;
        private final ExecutionListener listener;
        private final Redactor redactor;
        private final RunOptions options;
        private final String stamp;
        private final long start = System.nanoTime();
        private final String node;
        private final NodeLogger log;
        private final Journal journal = new Journal();
        private final PrivilegedScript script = new PrivilegedScript();
        private final StepContext ctx;
        private final String installDir;
        private final List<Step> steps;
        private int next;
        private boolean waited;
        private boolean aborted;
        private volatile String failure;

        NodeRun(Plan plan, PlanContext pctx, ActionSpec spec, Target target, NodeReport nr, ExecutionListener listener,
                Redactor redactor, RunOptions options, String stamp) {
            this.plan = plan;
            this.pctx = pctx;
            this.spec = spec;
            this.target = target;
            this.nr = nr;
            this.listener = listener;
            this.redactor = redactor;
            this.options = options;
            this.stamp = stamp;
            this.node = target.name();
            this.log = new NodeLogger(node, listener, nr, redactor);
            this.ctx = new StepContext(runtime, spec, target, log, journal, script, new ConcurrentHashMap<>(),
                    () -> options.abort().requested());
            this.installDir = TargetPaths.normalize(spec.getDeployment().installDirOf(node));
            this.steps = plan.stepsFor(node);
        }

        /** 执行到下一个等待点或结束。返回 true：停在等待点，还没有结束。 */
        boolean runSegment() {
            if (next == 0 && !waited) {
                journal.protectAll(readDataPaths(target, installDir));
                nr.status(NodeStatus.RUNNING);
            }
            while (next < steps.size() && failure == null) {
                Step s = steps.get(next);
                if (s.waitsForAllNodes() && !waited) {
                    waited = true;
                    log.info(I18n.t("engine.waitNodes"));
                    return true;
                }
                waited = false;
                runStep(s, next);
                next++;
            }
            finish();
            return false;
        }

        /** 其他节点失败，本节点不再继续。 */
        void stop(String reason) {
            failure = reason;
            finish();
        }

        private void runStep(Step s, int i) {
            String desc = describe(s, pctx.forNode(node));
            if (options.abort().requested()) {
                aborted = true;
                failure = I18n.t("common.aborted");
                return;
            }
            nr.steps(i, steps.size(), desc);
            listener.stepStarted(node, i + 1, steps.size(), desc);
            log.info("[{}/{}] {}", i + 1, steps.size(), desc);
            long t0 = System.nanoTime();
            try {
                if (options.failAt() != null
                        && (options.failAt().equals(s.id()) || options.failAt().equals(node + ":" + s.id()))) {
                    throw new StepException(I18n.t("engine.faultInjection", s.id()));
                }
                s.execute(ctx);
                listener.stepFinished(node, i + 1, steps.size(), desc, true, Duration.ofNanos(System.nanoTime() - t0));
            } catch (RuntimeException e) {
                listener.stepFinished(node, i + 1, steps.size(), desc, false, Duration.ofNanos(System.nanoTime() - t0));
                aborted = options.abort().requested() && e instanceof StepException;
                failure = I18n.t("engine.stepFailed", desc, redactor.apply(rootMessage(e)));
            }
        }

        private void finish() {
            nr.steps(failure == null ? steps.size() : nr.stepsDone(), steps.size(), null);

            NodeStatus status = NodeStatus.SUCCEEDED;
            if (failure == null) {
                List<Check> post = plan.checks(Phase.POST);
                if (!post.isEmpty()) {
                    listener.phase(RunPhase.POSTCHECK);
                    if (!runChecks(post, spec, target, log, Phase.POST, spec.getChecks(), nr, listener)) {
                        failure = I18n.t("engine.postcheckFailed");
                        status = NodeStatus.POSTCHECK_FAILED;
                    }
                }
            } else {
                status = aborted ? NodeStatus.ABORTED : NodeStatus.FAILED;
            }

            if (failure != null) {
                log.error(failure);
                nr.error(failure);
                log.warn(I18n.t("engine.rollbackStart"));
                int left = journal.rollback(target, (name, managerId) -> undoService(spec, target, log, name, managerId),
                        line -> log.info(line));
                if (left > 0) {
                    log.warn(I18n.t("engine.rollbackIncomplete"), left);
                }
            } else {
                writePrivilegedScript(target, installDir, script, nr, log, stamp);
                writeDataPaths(target, installDir, journal, log);
                writeServices(target, installDir, journal, log);
            }
            nr.status(status);
            writeRemoteLogs(target, installDir, journal, log, nr, stamp);
            nr.elapsed(Duration.ofNanos(System.nanoTime() - start));
            listener.nodeFinished(nr);
        }
    }

    private void undoService(ActionSpec spec, Target target, NodeLog log, String name, String managerId) {
        ServiceManager m = runtime.serviceManager(managerId)
                .orElseThrow(() -> new IllegalStateException(I18n.t("engine.noServiceManager", managerId)));
        StepContext c = new StepContext(runtime, spec, target, log, new Journal(), new PrivilegedScript(), null, null);
        m.uninstall(c, name);
    }

    private static String describe(Step s, PlanContext pctx) {
        try {
            return s.describe(pctx);
        } catch (RuntimeException e) {
            return s.id();
        }
    }

    // ------------------------------------------------------------------ 节点文件

    public static List<String> readDataPaths(Target target, String installDir) {
        String p = TargetPaths.join(installDir, DATA_PATHS_FILE);
        try {
            if (!target.exists(p)) {
                return List.of();
            }
            return Arrays.stream(target.readText(p).split("\\R")).map(String::trim)
                    .filter(l -> !l.isEmpty() && !l.startsWith("#")).toList();
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    public static List<ServiceRef> readServices(Target target, String installDir) {
        String p = TargetPaths.join(installDir, SERVICES_FILE);
        try {
            if (!target.exists(p)) {
                return List.of();
            }
            List<ServiceRef> out = new ArrayList<>();
            for (String line : target.readText(p).split("\\R")) {
                String l = line.trim();
                if (l.isEmpty() || l.startsWith("#")) {
                    continue;
                }
                String[] parts = l.split("\\s+");
                if (parts.length == 2) {
                    out.add(new ServiceRef(parts[0], parts[1]));
                }
            }
            return out;
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** 记录本次新注册的服务（与已有记录合并），卸载时才知道要注销哪些。 */
    private void writeServices(Target target, String installDir, Journal journal, NodeLog log) {
        Set<String> all = new LinkedHashSet<>();
        readServices(target, installDir).forEach(r -> all.add(r.name() + " " + r.managerId()));
        int before = all.size();
        all.addAll(journal.knownServices());
        if (all.size() == before || !hasContent(target, installDir)) {
            return;
        }
        try {
            ensureDir(target, TargetPaths.join(installDir, ".install"));
            target.writeText(TargetPaths.join(installDir, SERVICES_FILE),
                    I18n.t("engine.servicesFile", String.join("\n", all)));
        } catch (RuntimeException e) {
            log.warn(I18n.t("engine.writeFailed"), SERVICES_FILE, e.getMessage());
        }
    }

    private void writeDataPaths(Target target, String installDir, Journal journal, NodeLog log) {
        List<String> prot = journal.protectedPaths();
        if (prot.isEmpty() || !hasContent(target, installDir)) {
            return;
        }
        Set<String> all = new LinkedHashSet<>(readDataPaths(target, installDir));
        all.addAll(prot);
        try {
            ensureDir(target, TargetPaths.join(installDir, ".install"));
            target.writeText(TargetPaths.join(installDir, DATA_PATHS_FILE),
                    I18n.t("engine.dataPathsFile", String.join("\n", all)));
        } catch (RuntimeException e) {
            log.warn(I18n.t("engine.writeFailed"), DATA_PATHS_FILE, e.getMessage());
        }
    }

    private void writePrivilegedScript(Target target, String installDir, PrivilegedScript script, NodeReport nr,
                                       NodeLog log, String stamp) {
        if (script.isEmpty()) {
            return;
        }
        String ext = target.platform().isWindows() ? ".bat" : ".sh";
        String path = TargetPaths.join(installDir, ".install/root-actions-" + stamp + ext);
        try {
            ensureDir(target, TargetPaths.join(installDir, ".install"));
            target.writeText(path, script.render(target.platform(), runtime.product().displayName(), target.name()));
            nr.privilegedScript(path, script.commandLines());
            log.warn(I18n.t("engine.privilegedWritten"), script.commandLines().size(), path);
        } catch (RuntimeException e) {
            nr.privilegedScript(I18n.t("engine.privilegedNotWritten", path), script.commandLines());
            log.error(I18n.t("engine.rootScriptFailed"), e.getMessage());
        }
    }

    private void writeRemoteLogs(Target target, String installDir, Journal journal, NodeLogger log, NodeReport nr,
                                 String stamp) {
        String dir = TargetPaths.join(installDir, ".install");
        try {
            if (!target.isDirectory(dir)) {
                return;
            }
            String runLog = TargetPaths.join(dir, "run-" + stamp + ".log");
            target.writeText(runLog, log.fullText());
            target.writeText(TargetPaths.join(dir, "journal-" + stamp + ".log"), journal.render());
            nr.remoteLogPath(runLog);
        } catch (RuntimeException e) {
            // 节点日志写不进去不影响结果，本机日志里已有全部内容
        }
    }

    /** 程序目录里还有内容。卸载后可能留下一个空目录（没有权限删除它本身），不能再往里写东西。 */
    private static boolean hasContent(Target target, String installDir) {
        return target.isDirectory(installDir) && !target.list(installDir).isEmpty();
    }

    private static void ensureDir(Target target, String dir) {
        if (!target.isDirectory(dir)) {
            target.mkdirs(dir);
        }
    }

    // ------------------------------------------------------------------ 工具

    private static void enter(RunReport report, ExecutionListener listener, RunPhase phase) {
        report.phase(phase);
        listener.phase(phase);
    }

    private static void markRemaining(RunReport report, NodeStatus status) {
        for (NodeReport n : report.nodes()) {
            if (!n.status().isFinal()) {
                n.status(n.status() == NodeStatus.CHECK_FAILED ? NodeStatus.CHECK_FAILED : status);
            }
        }
    }

    private RunReport finish(RunReport report, ExecutionListener listener, LocalLog localLog, int code) {
        report.finish(code);
        listener.runFinished(report);
        localLog.close();
        return report;
    }

    private static <T> T get(Future<T> f) {
        try {
            return f.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(I18n.t("common.interrupted"), e);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable c = e.getCause();
            if (c instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException(c);
        }
    }

    static String rootMessage(Throwable e) {
        Throwable t = e;
        while ((t instanceof java.util.concurrent.ExecutionException || t.getMessage() == null) && t.getCause() != null) {
            t = t.getCause();
        }
        return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
    }

    // ------------------------------------------------------------------ 日志

    /** 节点日志：打码后同时送往监听器、报告尾部和节点日志缓冲。 */
    static final class NodeLogger implements NodeLog {
        private final String node;
        private final ExecutionListener listener;
        private final NodeReport report;
        private final Redactor redactor;
        private final StringBuffer full = new StringBuffer();

        NodeLogger(String node, ExecutionListener listener, NodeReport report, Redactor redactor) {
            this.node = node;
            this.listener = listener;
            this.report = report;
            this.redactor = redactor;
        }

        private void emit(ExecutionListener.Level level, String message, Object... args) {
            String line = redactor.apply(NodeLog.format(message, args));
            String stamped = LocalTime.now().format(TIME) + " " + level + " " + line;
            full.append(stamped).append('\n');
            report.appendLog(stamped);
            listener.log(node, level, line);
        }

        @Override
        public void info(String message, Object... args) {
            emit(ExecutionListener.Level.INFO, message, args);
        }

        @Override
        public void warn(String message, Object... args) {
            emit(ExecutionListener.Level.WARN, message, args);
        }

        @Override
        public void error(String message, Object... args) {
            emit(ExecutionListener.Level.ERROR, message, args);
        }

        String fullText() {
            return full.toString();
        }
    }

    /** 安装器本机日志 {@code logs/<动作>-<时间戳>.log}：记录全部事件。 */
    static final class LocalLog implements ExecutionListener {
        private final Path path;
        private final BufferedWriter out;
        private final Redactor redactor;

        private LocalLog(Path path, BufferedWriter out, Redactor redactor) {
            this.path = path;
            this.out = out;
            this.redactor = redactor;
        }

        static LocalLog open(Path dir, String name, Redactor redactor) {
            try {
                Files.createDirectories(dir);
                Path p = dir.resolve(name);
                return new LocalLog(p, Files.newBufferedWriter(p, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND), redactor);
            } catch (IOException e) {
                return new LocalLog(null, null, redactor);
            }
        }

        Path path() {
            return path;
        }

        private synchronized void write(String node, String level, String text) {
            if (out == null) {
                return;
            }
            try {
                out.write(LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME) + " [" + node + "] "
                        + level + " " + redactor.apply(text));
                out.newLine();
                out.flush();
            } catch (IOException ignored) {
                // 本机日志写失败不影响安装
            }
        }

        @Override
        public void runStarted(RunReport report) {
            write("*", "INFO", I18n.t("engine.log.start", report.action(), (report.dryRun() ? I18n.t("engine.log.dryRun") : "")));
        }

        @Override
        public void phase(RunPhase phase) {
            write("*", "INFO", "== " + phase.label());
        }

        @Override
        public void nodeConnected(NodeReport node) {
            write(node.node(), "INFO", I18n.t("engine.log.connected", node.platform(), node.privilege().label()));
        }

        @Override
        public void nodeConnectFailed(String node, String error) {
            write(node, "ERROR", I18n.t("common.connectFailed", error));
        }

        @Override
        public void checkOutcome(CheckOutcome o) {
            write(o.node(), o.blocking() ? "ERROR" : "INFO", I18n.t("engine.log.check", o.checkId(), o.statusLabel(), o.result().actual(), (o.result().hint() == null || o.result().passed() ? "" : " — " + o.result().hint())));
        }

        @Override
        public void log(String node, Level level, String line) {
            write(node, level.name(), line);
        }

        @Override
        public void nodeFinished(NodeReport node) {
            write(node.node(), "INFO", I18n.t("engine.log.nodeEnd", node.status().label(), (node.error() == null ? "" : I18n.t("common.commaSuffix", node.error()))));
        }

        @Override
        public void runFinished(RunReport report) {
            write("*", "INFO", I18n.t("engine.log.end", report.exitLabel(), report.exitCode()));
            for (String w : report.warnings()) {
                write("*", "WARN", w);
            }
        }

        synchronized void close() {
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ignored) {
                    // ignore
                }
            }
        }
    }
}
