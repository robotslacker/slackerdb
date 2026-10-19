package org.slackerdb.dbcli.daemon;

import org.slackerdb.common.utils.AppDaemon;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * dbcli 的守护形态支撑：把"拉起后台副本"这件事收在一处，命令行层
 * （{@link org.slackerdb.dbcli.Cli}）只负责选词与输出。
 *
 * <h2>形态</h2>
 * <pre>
 * dbcli --execute soak.sql [其它选项] --daemon true --pidfile &lt;p&gt;   # 后台跑脚本，立即返回并打印 pid
 * dbcli --execute soak.sql [其它选项]                                # 不带 --daemon 就是前台
 * </pre>
 *
 * <p><b>没有子命令、也没有 stop/status</b>：{@code --daemon} 本身就说清了"要后台"，
 * 再要求一个 {@code start} 子命令只是重复。{@code --pidfile} 保留 —— 后台副本仍把自己的 pid
 * 写进去，怎么处置（{@code taskkill} / {@code kill}）由使用者自己决定。</p>
 *
 * <h2>为什么复用 {@link AppDaemon}</h2>
 * <p>{@code --daemon} 属于"出错也不报错、只是行为不对"的选项（取值拼错会静默前台、子进程参数复制不全
 * 会少跑东西、忘了 {@code --daemon false} 会无限 fork），这些判定都收敛在 {@code AppDaemon} 里。
 * 这里只做一件它不做的事：<b>报告真正的守护进程 pid</b> —— 父进程拿不到后台 java 进程的 pid
 * （Windows 经 {@code cmd start} 拉起，拿到的是中间 shell 的 pid），因此这里等**副本自己写的 pidfile**
 * 出现，再把它作为 {@code Daemon started (pid n).} 报出去。</p>
 */
public final class CliDaemon {

    /** 参数/用法错误的退出码（与 picocli 自带的参数错误一致，见 §3.7）。 */
    public static final int EXIT_USAGE = 2;

    /** 运行时失败（pidfile 写不出来…）的退出码。 */
    public static final int EXIT_ERROR = 1;

    /** 等后台副本写 pidfile 的上限（毫秒）：冷启动一个 13 MB 的 jar 通常不到 1 秒。 */
    public static final long PID_WAIT_MILLIS = 10_000L;

    /** {@code --logfile} 的选项名（拉起后台副本时只用于提示信息）。 */
    private static final String LOG_OPTION_NAME = "logfile";

    // ------------------------------------------------------------------ 文案

    /** {@code --daemon} 只允许配合脚本执行（控制台模式不行）。 */
    public static final String REQUIRES_SCRIPT =
            "--daemon requires a script to run (use --execute <file> or pipe the script in).";

    public static String started(long pid) {
        return "Daemon started (pid " + pid + ").";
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
     * <p>两步都走 {@code AppDaemon}：{@code parseDaemonFlag} 认 {@code true}/{@code false}/
     * 裸写（写别的**直接报错**，不静默前台），{@code resolve} 表达"命令行显式给出时以命令行为准"
     * —— dbcli 没有配置文件，因此配置文件那一侧的取值恒为 false；走这条路径只是为了让
     * 取值规则只有一份实现。</p>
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
     * 拉起后台副本；给了 pidfile 就等它把 pid 写出来。
     *
     * @param anchor       用于推断当前 jar 的类（{@code Cli.class}）
     * @param options      有序选项（{@code AppDaemon.parse} 的结果，已剥掉 {@code --daemon}）
     * @param logTarget    {@code --logfile} 的取值，仅用于提示信息；可为 null
     * @param pidFileOption {@code --pidfile} 的原始取值（只用于文案）；可为 null
     * @param pidFile      解析后的 pidfile 路径；**null 表示没给 {@code --pidfile}**——
     *                     那就无可等，直接返回 "已拉起、pid 未知"
     * @throws Exception 拉不起来（找不到 shell / 子进程启动失败）
     */
    public static StartResult startInBackground(Class<?> anchor, List<AppDaemon.Option> options,
                                                String logTarget, String pidFileOption, Path pidFile)
            throws Exception {
        // 上一次运行留下的 pidfile 必须**先删掉**：这里等的是"这一次副本刚写的 pid"，
        // 而旧文件会被 waitForPidFile 当成新 pid 读走（父进程于是报出一个早就死掉的 pid）。
        deletePidFileQuietly(pidFile);
        // 没有子命令：命令行由 AppDaemon 按**原始顺序**拼装，并显式带 --daemon false（否则无限 fork）
        if (!AppDaemon.startInBackground(anchor, null, options, logTarget, LOG_OPTION_NAME, null)) {
            return new StartResult(false, null);
        }
        if (pidFile == null) {
            return new StartResult(true, null);
        }
        return new StartResult(true, waitForPidFile(new PidFile(pidFile)));
    }

    /** 尽力删掉旧的 pidfile（删不掉不影响结论：新副本会覆盖它）。 */
    private static void deletePidFileQuietly(Path pidFile) {
        if (pidFile == null) {
            return;
        }
        try {
            Files.deleteIfExists(pidFile);
        } catch (IOException ignored) {
            // 只读目录/句柄被占：让后面"等不到 pidfile"的结论如实报出来
        }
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

    // ------------------------------------------------------------------ 内部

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
