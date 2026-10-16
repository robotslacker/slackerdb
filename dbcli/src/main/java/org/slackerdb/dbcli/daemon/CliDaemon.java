package org.slackerdb.dbcli.daemon;

import org.slackerdb.common.utils.AppDaemon;

import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * {@code dbcli start|status|stop} 的守护形态支撑：把"拉起后台副本"与"按 pidfile 查活/停掉"两件事
 * 收在一处，命令行层（{@link org.slackerdb.dbcli.Cli}）只负责选词与输出。
 *
 * <h2>形态</h2>
 * <pre>
 * dbcli start  --execute soak.sql [其它选项] --daemon true --pidfile &lt;p&gt;   # 后台跑脚本，立即返回并打印 pid
 * dbcli status --pidfile &lt;p&gt;                                              # 运行中/未运行 + pid
 * dbcli stop   --pidfile &lt;p&gt;                                              # 先优雅停止，宽限期后仍在则强杀
 * </pre>
 *
 * <h2>为什么复用 {@link AppDaemon}</h2>
 * <p>{@code --daemon} 属于"出错也不报错、只是行为不对"的选项（取值拼错会静默前台、子进程参数复制不全
 * 会少跑东西、忘了 {@code --daemon false} 会无限 fork），这些坑在 dbserver/dbproxy 里已经踩过一遍并
 * 收敛成 {@code AppDaemon}。这里只做两件它不做的事：</p>
 * <ol>
 *   <li><b>把"警告后当前台"升级成参数错误</b>：{@code AppDaemon.applySubCommandRestriction} 对
 *       "非 start 子命令 + --daemon" 的处置是打一条警告后返回 false（当前台跑）。对服务端那样
 *       "start 才是服务本体"的形态够用，但 dbcli 的 {@code stop}/{@code status} 是控制面命令，
 *       静默降级会让使用者以为后台真的起了，因此 {@link org.slackerdb.dbcli.Cli} 在这里先给出明确
 *       错误（{@link #ONLY_START}）再exit；</li>
 *   <li><b>报告真正的守护进程 pid</b>：父进程拿不到后台 java 进程的 pid（Windows 经
 *       {@code cmd start} 拉起，拿到的是中间 shell 的 pid），因此这里等**副本自己写的 pidfile**
 *       出现，再把它作为 {@code Daemon started (pid n).} 报出去。</li>
 * </ol>
 */
public final class CliDaemon {

    /** 允许后台运行的子命令（与 {@code AppDaemon.applySubCommandRestriction} 的规则一致）。 */
    public static final String SUB_COMMAND_START = "start";

    /** 参数/用法错误的退出码（与 picocli 自带的参数错误一致，见 §3.7）。 */
    public static final int EXIT_USAGE = 2;

    /** 运行时失败（pidfile 不存在、停不掉…）的退出码。 */
    public static final int EXIT_ERROR = 1;

    /**
     * {@code stop} 的优雅停止宽限期（毫秒）：先 {@code destroy()}（POSIX 上是 SIGTERM），
     * 超过它还在跑才 {@code destroyForcibly()}。与 {@code job.JobManager} 的取值一致，
     * 这样"停作业"和"停守护进程"的手感相同。
     */
    public static final long STOP_GRACE_MILLIS = 3_000L;

    /** 等后台副本写 pidfile 的上限（毫秒）：冷启动一个 13 MB 的 jar 通常不到 1 秒。 */
    public static final long PID_WAIT_MILLIS = 10_000L;

    /** {@code --logfile} 的选项名（拉起后台副本时只用于提示信息）。 */
    private static final String LOG_OPTION_NAME = "logfile";

    // ------------------------------------------------------------------ 文案

    /** 缺 {@code --pidfile}：后台进程必须能被找到。 */
    public static final String MISSING_PIDFILE = "Missing --pidfile for the daemon.";

    /** {@code --daemon} 只跟 {@code start} 一起用。 */
    public static final String ONLY_START = "--daemon is only supported by 'start'.";

    /** {@code --daemon} 只允许配合脚本执行（控制台模式不行）。 */
    public static final String REQUIRES_SCRIPT =
            "--daemon requires a script to run (use --execute <file> or pipe the script in).";

    /** pidfile 在、但里面的 pid 不是一个数（空文件 / 内容坏了）：说"没在运行"，不假装有 pid。 */
    public static final String NOT_RUNNING = "Daemon is not running.";

    public static String started(long pid) {
        return "Daemon started (pid " + pid + ").";
    }

    public static String running(long pid) {
        return "Daemon is running (pid " + pid + ").";
    }

    public static String stopped(long pid) {
        return "Daemon stopped (pid " + pid + ").";
    }

    /** pidfile 在、pid 不是活的：明确说"未运行"，并指出这个文件可能是陈旧的。 */
    public static String stale(String pidFileOption) {
        return "Daemon is not running (stale pid file [" + pidFileOption + "]).";
    }

    public static String pidFileMissing(String pidFileOption) {
        return "PID file [" + pidFileOption + "] does not exist.";
    }

    public static String stopFailed(long pid) {
        return "Cannot stop the daemon (pid " + pid + ").";
    }

    public static String pidFileNotWritten(String pidFileOption) {
        return "Daemon started, but the PID file [" + pidFileOption + "] was not written within "
                + (PID_WAIT_MILLIS / 1000) + " seconds.";
    }

    public static String cannotWritePidFile(String pidFileOption, String reason) {
        return "Cannot write the PID file [" + pidFileOption + "]: " + reason;
    }

    public static String cannotStart(String reason) {
        return "Cannot start the daemon: " + reason;
    }

    private CliDaemon() {
    }

    // -------------------------------------------------------------- 参数意图

    /**
     * 把命令行上的 {@code --daemon} 取值收敛成 {@link AppDaemon.DaemonIntent}。
     *
     * <p>三步都走 {@code AppDaemon}：{@code parseDaemonFlag} 认 {@code true}/{@code false}/
     * 裸写（写别的**直接报错**，不静默前台），{@code resolve} 表达"命令行显式给出时以命令行为准"
     * —— dbcli 没有配置文件，因此配置文件那一侧的取值恒为 false，走这条只是为了与
     * dbserver/dbproxy 保持同一条决策路径。</p>
     *
     * @param daemonOption {@code --daemon} 的取值；null 表示命令行上没给
     * @throws IllegalArgumentException 取值既不是 true 也不是 false
     */
    public static AppDaemon.DaemonIntent intent(String daemonOption) {
        if (daemonOption == null) {
            return AppDaemon.resolve(new AppDaemon.DaemonIntent(false, false), false);
        }
        return AppDaemon.resolve(
                new AppDaemon.DaemonIntent(AppDaemon.parseDaemonFlag(daemonOption), true), false);
    }

    /**
     * 只有 {@code start} 允许后台（规则本身在 {@link AppDaemon#applySubCommandRestriction} 里）。
     *
     * <p>调用方必须先拦住"非 start + --daemon"（{@link #ONLY_START}），否则这里会按 AppDaemon 的
     * 默认处置**打一条警告**然后返回 false —— 那条警告对使用者没有约束力，不如直接报错。</p>
     */
    public static boolean requestedFor(String subCommand, AppDaemon.DaemonIntent intent) {
        return AppDaemon.applySubCommandRestriction(intent, subCommand, null);
    }

    // ------------------------------------------------------- 拉起后台副本

    /**
     * 拉起后台副本的结果。
     *
     * @param background true = 已经拉起（父进程应当立即退出）；false = 开发模式（不是从 jar 启动），
     *                   无法脱离当前进程，调用方应当继续**前台**运行
     * @param pid        后台副本的 pid（来自副本自己写的 pidfile）；{@code background=false} 时为 null
     */
    public record StartResult(boolean background, Long pid) {
    }

    /**
     * 拉起后台副本并等它把 pidfile 写出来。
     *
     * @param anchor       用于推断当前 jar 的类（{@code Cli.class}）
     * @param options      有序选项（{@code AppDaemon.parse} 的结果，已剥掉 {@code --daemon}）
     * @param logTarget    {@code --logfile} 的取值，仅用于提示信息；可为 null
     * @param pidFileOption {@code --pidfile} 的原始取值（只用于文案）
     * @param pidFile      解析后的 pidfile 路径
     * @throws Exception 拉不起来（找不到 shell / 子进程启动失败）
     */
    public static StartResult startInBackground(Class<?> anchor, List<AppDaemon.Option> options,
                                                String logTarget, String pidFileOption, Path pidFile)
            throws Exception {
        // 子进程命令行由 AppDaemon 按**原始顺序**拼装，并显式带 --daemon false（否则无限 fork）
        if (!AppDaemon.startInBackground(anchor, SUB_COMMAND_START, options, logTarget,
                LOG_OPTION_NAME, null)) {
            return new StartResult(false, null);
        }
        return new StartResult(true, waitForPidFile(new PidFile(pidFile)));
    }

    /** 轮询等副本写 pidfile（写不出来就是超时，如实报告而不是假装成功）。 */
    private static Long waitForPidFile(PidFile pidFile) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PID_WAIT_MILLIS);
        while (true) {
            Long pid = pidFile.read();
            if (pid != null) {
                return pid;
            }
            if (System.nanoTime() >= deadline) {
                return null;
            }
            if (!sleepQuietly(50L)) {
                return null;
            }
        }
    }

    // ---------------------------------------------------------------- status

    /**
     * {@code dbcli status --pidfile <p>}。
     *
     * <p>输出的流分工与 dbcli 的既有纪律一致：<b>状态</b>（在跑/没在跑）是这条命令的产物 → stdout；
     * <b>用不了</b>（没给 pidfile、文件不存在）是错误 → stderr。</p>
     *
     * @param pidFileOption 原始取值（文案里照抄用户写的那份）
     * @param pidFile       解析后的路径
     * @return 0 = 在跑；{@link #EXIT_USAGE} = 参数缺；{@link #EXIT_ERROR} = 没在跑
     */
    public static int status(PrintWriter out, PrintWriter err, String pidFileOption, Path pidFile) {
        if (pidFileOption == null || pidFileOption.isBlank()) {
            err.println(MISSING_PIDFILE);
            err.flush();
            return EXIT_USAGE;
        }
        PidFile file = new PidFile(pidFile);
        if (!file.exists()) {
            err.println(pidFileMissing(pidFileOption));
            err.flush();
            return EXIT_ERROR;
        }
        Long pid = file.read();
        if (pid == null) {
            // 文件在、但没有可用的 pid：不能编一个出来，如实说"没在运行"
            out.println(NOT_RUNNING);
            out.flush();
            return EXIT_ERROR;
        }
        if (!PidFile.isAlive(pid)) {
            out.println(stale(pidFileOption));
            out.flush();
            return EXIT_ERROR;
        }
        out.println(running(pid));
        out.flush();
        return 0;
    }

    // ------------------------------------------------------------------ stop

    /**
     * {@code dbcli stop --pidfile <p>}：先优雅停止（{@code destroy()}），宽限期后仍在则强杀；
     * 确认进程不在之后删掉 pidfile（被强杀的进程没有机会清理自己）。
     *
     * @return 0 = 已经停掉；{@link #EXIT_USAGE} = 参数缺；{@link #EXIT_ERROR} = 没在跑或停不掉
     */
    public static int stop(PrintWriter out, PrintWriter err, String pidFileOption, Path pidFile) {
        if (pidFileOption == null || pidFileOption.isBlank()) {
            err.println(MISSING_PIDFILE);
            err.flush();
            return EXIT_USAGE;
        }
        PidFile file = new PidFile(pidFile);
        if (!file.exists()) {
            err.println(pidFileMissing(pidFileOption));
            err.flush();
            return EXIT_ERROR;
        }
        Long pid = file.read();
        if (pid == null) {
            out.println(NOT_RUNNING);
            out.flush();
            file.deleteQuietly();
            return EXIT_ERROR;
        }
        if (!PidFile.isAlive(pid)) {
            out.println(stale(pidFileOption));
            out.flush();
            file.deleteQuietly();
            return EXIT_ERROR;
        }

        ProcessHandle handle = ProcessHandle.of(pid).orElse(null);
        if (handle == null) {
            out.println(stale(pidFileOption));
            out.flush();
            file.deleteQuietly();
            return EXIT_ERROR;
        }
        handle.destroy();
        if (!waitForExit(pid, STOP_GRACE_MILLIS)) {
            handle.destroyForcibly();
            waitForExit(pid, STOP_GRACE_MILLIS);
        }
        if (PidFile.isAlive(pid)) {
            // 停不掉时**保留** pidfile：留着现场，使用者还能重试或手工处理
            err.println(stopFailed(pid));
            err.flush();
            return EXIT_ERROR;
        }
        file.deleteQuietly();
        out.println(stopped(pid));
        out.flush();
        return 0;
    }

    // ------------------------------------------------------------------ 内部

    /** 等进程退出（轮询，最多 {@code millis} 毫秒）；返回"是否已经退出"。 */
    private static boolean waitForExit(long pid, long millis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        while (PidFile.isAlive(pid)) {
            if (System.nanoTime() >= deadline) {
                return false;
            }
            if (!sleepQuietly(50L)) {
                return !PidFile.isAlive(pid);
            }
        }
        return true;
    }

    /** 睡一小会儿；被中断时恢复标志并返回 false（调用方据此提前收尾）。 */
    private static boolean sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
