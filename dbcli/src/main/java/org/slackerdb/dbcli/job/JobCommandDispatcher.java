package org.slackerdb.dbcli.job;

import org.slackerdb.dbcli.common.CommandOutcome;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code _JOB} 的动作分派器：把 IR 变成"要打印的结果"（与 {@code _SSH}/{@code _COMPARE} 同构）。
 *
 * <h2>动作与文案</h2>
 * <pre>
 *   JOBMANAGER ON/OFF      → "Job manager started." / "Job manager stopped."
 *   CREATE &lt;名&gt; k=v…      → "Job [名] created."
 *   SET &lt;名&gt; k=v…         → "Job [名] parameters updated."
 *   START &lt;名&gt;            → "Job [名] started."
 *   WAIT &lt;名&gt; [timeout=秒] → 作业类："Job [名] finished with exit code N." / "… wait timed out."
 *                             （终态不是 DONE/FAILED 时按状态词："Job [名] aborted."/"… shutdown."/
 *                              "… timeout."）
 *                             定时点："Timer point [名] released." / "… wait timed out."
 *   SHOW &lt;名&gt;             → 结果集（表头 name/state/thread/elapsed/exitCode；thread 列在两种执行层下的
 *                              取值见类注释末尾）
 *   ABORT &lt;名&gt;            → "Job [名] aborted."
 *   SHUTDOWN &lt;名&gt;         → "Job [名] shutdown."
 *   TIMER &lt;点名&gt;          → "Timer point [点名] released."
 *   REGISTER/DEREGISTER    → "Worker [名] registered." / "Worker [名] deregistered."
 * </pre>
 *
 * <p><b>WAIT 的名字解析</b>：先按作业名（区分大小写），再按定时点名（**不区分大小写**）；
 * 可用 {@code JOB:} / {@code TIMER:} 前缀强制指定（前缀也不区分大小写）；两者都不是时报错（不静默挂住）。
 * {@code timeout} 的单位是**秒**，参数名不区分大小写（{@code timeout=} / {@code TIMEOUT=} 都认）；
 * 文案里回显的是**调用方写的原样名字**。</p>
 *
 * <p><b>参数名大小写不敏感</b>（{@code create}/{@code set} 的参数映射见 {@code DbcliJobSpecFactory}）：
 * 代价是"参数名不再能当同名变量用"（{@code MODE=process} 被编排参数吃掉），
 * 而**其余** {@code k=v} 变成的脚本变量仍然区分大小写。</p>
 *
 * <p><b>作业的执行层</b>由 {@code _JOB CREATE … mode=<thread|process>} 决定（缺省 {@code thread}）：
 * 线程模式与任意深度的作业共享同一个 {@link JobManager}，{@code _JOB TIMER} 因此能唤醒作业脚本里的
 * {@code _JOB WAIT TIMER:…}（零 IPC）；进程模式下同一件事由 SQLite 同步库完成（跨进程）。
 * 两种模式下 {@code SHOW} 的 {@code thread} 列都表示"作业的运行身份"：线程模式是线程名
 * （{@code dbcli-job-<作业名>}），进程模式是 {@code pid <n>}，未启动时为空。</p>
 */
public final class JobCommandDispatcher {

    private final JobManager manager;

    public JobCommandDispatcher(JobManager manager) {
        this.manager = manager;
    }

    public JobManager manager() {
        return manager;
    }

    /** 执行一条 {@code _JOB} 命令。 */
    public List<CommandOutcome> execute(Map<String, Object> ir) {
        List<CommandOutcome> outcomes = new ArrayList<>();
        String action = String.valueOf(ir.get("action"));
        try {
            switch (action) {
                case "startJobmanager" -> {
                    manager.start();
                    outcomes.add(status("Job manager started."));
                }
                case "stopJobmanager" -> {
                    manager.stop();
                    outcomes.add(status("Job manager stopped."));
                }
                case "create" -> {
                    String name = requireText(ir, "jobName");
                    manager.create(name, parameters(ir));
                    outcomes.add(status("Job [" + name + "] created."));
                }
                case "set" -> {
                    String name = requireText(ir, "jobName");
                    manager.setParameters(name, parameters(ir));
                    outcomes.add(status("Job [" + name + "] parameters updated."));
                }
                case "start" -> {
                    String name = requireText(ir, "jobName");
                    manager.start(name);
                    outcomes.add(status("Job [" + name + "] started."));
                }
                case "wait" -> wait(ir, outcomes);
                case "show" -> {
                    String name = requireText(ir, "jobName");
                    Job job = manager.show(name);
                    List<List<Object>> rows = new ArrayList<>();
                    rows.add(new ArrayList<>(job.describe()));
                    outcomes.add(new CommandOutcome.Table(
                            List.of("name", "state", "thread", "elapsed", "exitCode"), rows));
                }
                case "abort" -> {
                    String name = requireText(ir, "jobName");
                    manager.abort(name);
                    outcomes.add(status("Job [" + name + "] aborted."));
                }
                case "shutdown" -> {
                    String name = requireText(ir, "jobName");
                    manager.shutdown(name);
                    outcomes.add(status("Job [" + name + "] shutdown."));
                }
                case "timer" -> {
                    String point = requireText(ir, "timerPoint");
                    manager.releaseTimer(point);
                    outcomes.add(status("Timer point [" + point + "] released."));
                }
                case "register" -> {
                    String name = ir.get("jobName") == null ? "WORKER" : String.valueOf(ir.get("jobName"));
                    manager.registerWorker(name);
                    outcomes.add(status("Worker [" + name + "] registered."));
                }
                case "deregister" -> {
                    String name = ir.get("jobName") == null ? "WORKER" : String.valueOf(ir.get("jobName"));
                    manager.deregisterWorker(name);
                    outcomes.add(status("Worker [" + name + "] deregistered."));
                }
                default -> outcomes.add(new CommandOutcome.Error("Unknown job action [" + action + "]."));
            }
        } catch (JobException jobError) {
            outcomes.add(new CommandOutcome.Error(jobError.getMessage()));
        }
        return outcomes;
    }

    // ------------------------------------------------------------------ 内部

    private void wait(Map<String, Object> ir, List<CommandOutcome> outcomes) {
        String name = requireText(ir, "jobName");
        Long timeoutMillis = timeoutMillis(ir);
        JobManager.WaitResult result = manager.waitFor(name, timeoutMillis);
        String resolved = result.resolvedName();
        if (result.job() == null) {
            outcomes.add(status(result.timerReleased()
                    ? "Timer point [" + resolved + "] released."
                    : "Timer point [" + resolved + "] wait timed out."));
            return;
        }
        Job job = result.job();
        if (result.timedOut()) {
            // 超时是"这次等待没等到"，不是作业状态：作业可能仍在运行
            outcomes.add(status("Job [" + resolved + "] wait timed out."));
            return;
        }
        switch (job.state()) {
            case DONE, FAILED -> outcomes.add(status("Job [" + resolved + "] finished with exit code "
                    + job.exitCode() + "."));
            default -> outcomes.add(status("Job [" + resolved + "] " + job.state().name().toLowerCase(
                    java.util.Locale.ROOT) + "."));
        }
    }

    /**
     * IR 的 {@code param} 里取 {@code timeout}（**秒**，允许小数），转成毫秒。
     *
     * <p>参数名大小写不敏感（与 {@code _JOB CREATE/SET} 的参数名同一条纪律）：
     * {@code timeout=30} / {@code TIMEOUT=30} / {@code Timeout=30} 都是"这次等待的时限"。
     * 别的键（{@code wait} 没有别的键）一律不认，写错了只会退化成默认超时，不会静默改变别的语义。</p>
     */
    private static Long timeoutMillis(Map<String, Object> ir) {
        Object value = null;
        for (Map.Entry<String, String> parameter : parameters(ir).entrySet()) {
            if (JobSpec.OPTION_TIMEOUT.equalsIgnoreCase(parameter.getKey().strip())) {
                value = parameter.getValue();
                break;
            }
        }
        if (value == null) {
            return null;
        }
        try {
            return (long) (Double.parseDouble(String.valueOf(value).strip()) * 1000.0);
        } catch (NumberFormatException badNumber) {
            throw new JobException("Job wait timeout must be a number of seconds, but was [" + value + "].");
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> parameters(Map<String, Object> ir) {
        Object value = ir.get("param");
        Map<String, String> parameters = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                parameters.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
            }
        }
        return parameters;
    }

    private static String requireText(Map<String, Object> ir, String key) {
        Object value = ir.get(key);
        if (value == null || String.valueOf(value).isBlank()) {
            throw new JobException("Job command needs a '" + key + "' value.");
        }
        return String.valueOf(value);
    }

    private static CommandOutcome status(String text) {
        return new CommandOutcome.Status(text);
    }
}
