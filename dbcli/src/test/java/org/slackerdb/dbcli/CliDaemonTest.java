package org.slackerdb.dbcli;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.dbcli.daemon.PidFile;
import org.slackerdb.dbcli.repl.ScriptedLineSource;
import picocli.CommandLine;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code dbcli start|stop|status} 与 {@code --daemon/--pidfile} 的命令行级测试
 * （设计见 docs/dbcli-design.md §3.3.1）。
 *
 * <p>两类验证：</p>
 * <ol>
 *   <li><b>参数校验</b>：逐字断言消息与退出码（缺 {@code --pidfile}、{@code --daemon} 配控制台、
 *       {@code --daemon} 配非 start 子命令、{@code --daemon maybe}、{@code start} 缺脚本）；</li>
 *   <li><b>pidfile 生命周期</b>：用**真实子进程**跑（{@code java -cp <同一 classpath> Main start …}），
 *       断言"pidfile 写出来了 + pid 活着 → status 说在跑 → stop 之后进程没了、pidfile 也没了"，
 *       以及"文件里的 pid 不是活的 → 陈旧文件提示"。不 mock 进程，因为这一层要验的正是"进程真的在/真的没了"。</li>
 * </ol>
 */
class CliDaemonTest {

    @TempDir
    Path tempDir;

    /** 本测试启动过的所有子进程：无论如何都在收尾时收掉，不留孤儿。 */
    private final List<Process> children = new ArrayList<>();

    @AfterEach
    void killChildren() {
        for (Process child : children) {
            if (child.isAlive()) {
                child.destroyForcibly();
                try {
                    child.waitFor(10, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        children.clear();
    }

    private static final class Result {
        final String out;
        final String err;
        final int exitCode;

        Result(String out, String err, int exitCode) {
            this.out = out;
            this.err = err;
            this.exitCode = exitCode;
        }

        /** stdout 去掉行尾（平台换行符不进断言，消息本身仍逐字比对）。 */
        String outText() {
            return out.strip();
        }

        String errText() {
            return err.strip();
        }
    }

    /** 跑一次命令行；stdin 默认给空流（避免测试真去读进程标准输入），控制台形态用 {@link #runConsole}。 */
    private Result run(String stdinText, String... args) {
        return execute(null, stdinText, args);
    }

    /** 控制台形态：注入预置输入行，因此不需要 TTY。 */
    private Result runConsole(String... args) {
        return execute(new ScriptedLineSource(List.of()), null, args);
    }

    private Result execute(ScriptedLineSource lineSource, String stdinText, String... args) {
        Cli cli = new Cli();
        if (lineSource != null) {
            cli.setLineSource(lineSource);
        }
        cli.setStdin(new ByteArrayInputStream(
                stdinText == null ? new byte[0] : stdinText.getBytes(StandardCharsets.UTF_8)));
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine commandLine = new CommandLine(cli);
        commandLine.setOut(new PrintWriter(out, true));
        commandLine.setErr(new PrintWriter(err, true));
        int exitCode = commandLine.execute(args);
        return new Result(out.toString(), err.toString(), exitCode);
    }

    private Path script(String name, String text) throws IOException {
        Path file = tempDir.resolve(name);
        Files.writeString(file, text);
        return file;
    }

    // ---------------------------------------------------------------- 参数校验

    @Test
    @DisplayName("--daemon 没给 --pidfile：报『Missing --pidfile for the daemon.』并退出 2")
    void daemonRequiresPidFile() throws Exception {
        Path script = script("ok.sql", "_echo t\nok\necho off\n");

        Result result = run(null, "start", "--execute", script.toString(), "--daemon", "true");

        assertEquals(2, result.exitCode);
        assertEquals("Missing --pidfile for the daemon.", result.errText());
        assertEquals("", result.out);
    }

    @Test
    @DisplayName("--daemon 没配 start 子命令：报『--daemon is only supported by 'start'.』并退出 2")
    void daemonOnlyForStart() throws Exception {
        Path pidFile = tempDir.resolve("no-subcommand.pid");
        Path script = script("ok2.sql", "_echo t\nok\necho off\n");

        Result result = run(null, "--execute", script.toString(), "--daemon", "true",
                "--pidfile", pidFile.toString());

        assertEquals(2, result.exitCode);
        assertEquals("--daemon is only supported by 'start'.", result.errText());
        assertFalse(Files.exists(pidFile), "被拒的调用不该留下 pidfile");
    }

    @Test
    @DisplayName("--daemon 配 stop/status：同样只允许 start（控制面命令不被静默降级）")
    void daemonRejectedByControlCommands() {
        Path pidFile = tempDir.resolve("ctrl.pid");

        Result status = run(null, "status", "--pidfile", pidFile.toString(), "--daemon", "true");
        assertEquals(2, status.exitCode);
        assertEquals("--daemon is only supported by 'start'.", status.errText());

        Result stop = run(null, "stop", "--pidfile", pidFile.toString(), "--daemon", "true");
        assertEquals(2, stop.exitCode);
        assertEquals("--daemon is only supported by 'start'.", stop.errText());
    }

    @Test
    @DisplayName("--daemon 取值写错（maybe）：直接报错，不静默前台运行")
    void daemonValueMustBeTrueOrFalse() throws Exception {
        Path pidFile = tempDir.resolve("maybe.pid");
        Path script = script("ok3.sql", "_echo t\nok\necho off\n");

        Result result = run(null, "start", "--execute", script.toString(),
                "--pidfile", pidFile.toString(), "--daemon", "maybe");

        assertEquals(2, result.exitCode);
        assertEquals("--daemon must be true or false (got: maybe)", result.errText());
        assertFalse(Files.exists(pidFile));
    }

    @Test
    @DisplayName("裸写 --daemon 等价 true，且不会吞掉紧跟其后的选项")
    void bareDaemonMeansTrue() throws Exception {
        Path pidFile = tempDir.resolve("bare.pid");
        Path script = script("bare.sql", "_echo t\nbare\necho off\n");

        // 测试 JVM 不是从 jar 启动的 -> AppDaemon 判定为开发模式：打印提示后**当前台**跑完脚本。
        // 这里验的正是"裸写被认成 true（否则会因为缺少 --pidfile/脚本而报错），
        // 且 --pidfile/--execute 没有被 --daemon 当成取值吞掉"。
        Result result = run(null, "start", "--daemon", "--pidfile", pidFile.toString(),
                "--execute", script.toString());

        assertEquals(0, result.exitCode, "stderr: " + result.err);
        assertTrue(result.out.contains("bare"), result.out);
        assertFalse(Files.exists(pidFile), "脚本跑完（进程退出）后 pidfile 应当被清掉");
    }

    @Test
    @DisplayName("--daemon 没脚本可跑（没有 --execute 也没有管道输入）：退出 2 并给出提示")
    void daemonRequiresAScript() {
        Path pidFile = tempDir.resolve("noscript.pid");

        Result result = run(null, "start", "--daemon", "true", "--pidfile", pidFile.toString());

        assertEquals(2, result.exitCode);
        assertEquals("--daemon requires a script to run (use --execute <file> or pipe the script in).",
                result.errText());
        assertFalse(Files.exists(pidFile));
    }

    @Test
    @DisplayName("--daemon 配控制台模式：拒绝（控制台后台跑没有意义）")
    void daemonRejectsConsoleMode() {
        Path pidFile = tempDir.resolve("console.pid");

        Result result = runConsole("start", "--daemon", "true", "--pidfile", pidFile.toString());

        assertEquals(2, result.exitCode);
        assertEquals("--daemon requires a script to run (use --execute <file> or pipe the script in).",
                result.errText());
    }

    @Test
    @DisplayName("--daemon false 与不写 --daemon 一样：前台跑完脚本，退出码就是脚本退出码")
    void explicitDaemonFalseRunsInForeground() throws Exception {
        Path pidFile = tempDir.resolve("foreground.pid");
        Path script = script("foreground.sql", "_echo t\nforeground\necho off\n");

        Result result = run(null, "start", "--execute", script.toString(),
                "--pidfile", pidFile.toString(), "--daemon", "false");

        assertEquals(0, result.exitCode, "stderr: " + result.err);
        assertTrue(result.out.contains("foreground"), result.out);
        assertFalse(result.out.contains("Daemon started"), result.out);
        // 前台跑完后进程自己清掉 pidfile（异常退出也尽力清，见 Cli.call 的 finally）
        assertFalse(Files.exists(pidFile), "前台跑完不该留下 pidfile");
    }

    @Test
    @DisplayName("--daemon 配 stdin 管道：被认成『有脚本』（不是控制台），开发模式下当前台跑完")
    void daemonAcceptsAPipedScript() throws Exception {
        Path pidFile = tempDir.resolve("piped.pid");

        Result result = run("_echo t\npiped-in-the-background\necho off\n",
                "start", "--daemon", "true", "--pidfile", pidFile.toString());

        assertEquals(0, result.exitCode, "stderr: " + result.err);
        assertTrue(result.out.contains("piped-in-the-background"), result.out);
        assertFalse(Files.exists(pidFile), "跑完（进程退出）后 pidfile 应当被清掉");
    }

    @Test
    @DisplayName("管道形态的副本命令行：新增/替换 --execute 指向临时脚本，并带上『跑完删掉』的内部开关")
    void pipedScriptIsMaterializedForTheBackgroundCopy() throws Exception {
        Path tempScript = tempDir.resolve("materialized.sql");
        List<org.slackerdb.common.utils.AppDaemon.Option> withExecute = List.of(
                new org.slackerdb.common.utils.AppDaemon.Option("pidfile", "p.pid"),
                new org.slackerdb.common.utils.AppDaemon.Option("execute", "-"));
        List<org.slackerdb.common.utils.AppDaemon.Option> withoutExecute = List.of(
                new org.slackerdb.common.utils.AppDaemon.Option("pidfile", "p.pid"));

        // --execute 已经在：只换取值（位置不变）
        List<String> replaced = Cli.withDaemonScriptTemp(withExecute, tempScript).stream()
                .flatMap(option -> option.toArguments().stream()).toList();
        assertEquals(List.of("--pidfile", "p.pid", "--execute", tempScript.toString(),
                "--daemon-script-temp"), replaced);

        // 管道形态（没有 --execute）：追加一对，副本才能知道脚本在哪
        List<String> appended = Cli.withDaemonScriptTemp(withoutExecute, tempScript).stream()
                .flatMap(option -> option.toArguments().stream()).toList();
        assertEquals(List.of("--pidfile", "p.pid", "--execute", tempScript.toString(),
                "--daemon-script-temp"), appended);
    }

    @Test
    @DisplayName("脚本失败（退出码 1）也要清掉 pidfile：异常退出同样尽力清理")
    void pidFileIsRemovedWhenTheRunFails() throws Exception {
        Path pidFile = tempDir.resolve("failed.pid");
        Path script = script("failed.sql", "_assert 1 = 2, bad\n");

        Result result = run(null, "start", "--execute", script.toString(),
                "--pidfile", pidFile.toString());

        assertEquals(1, result.exitCode, "stderr: " + result.err);
        assertFalse(Files.exists(pidFile), "脚本失败退出时也要清掉 pidfile");
    }

    @Test
    @DisplayName("status/stop 缺 --pidfile：退出 2 + 『Missing --pidfile for the daemon.』")
    void controlCommandsNeedPidFile() {
        Result status = run(null, "status");
        assertEquals(2, status.exitCode);
        assertEquals("Missing --pidfile for the daemon.", status.errText());

        Result stop = run(null, "stop");
        assertEquals(2, stop.exitCode);
        assertEquals("Missing --pidfile for the daemon.", stop.errText());
    }

    @Test
    @DisplayName("pidfile 不存在：status/stop 都报『PID file [...] does not exist.』并退出 1")
    void missingPidFileIsReported() {
        String pidFile = tempDir.resolve("never-created.pid").toString();

        Result status = run(null, "status", "--pidfile", pidFile);
        assertEquals(1, status.exitCode);
        assertEquals("PID file [" + pidFile + "] does not exist.", status.errText());

        Result stop = run(null, "stop", "--pidfile", pidFile);
        assertEquals(1, stop.exitCode);
        assertEquals("PID file [" + pidFile + "] does not exist.", stop.errText());
    }

    @Test
    @DisplayName("未知子命令：给可读错误（不退化成『无参数打印帮助』）")
    void unknownSubCommandIsRejected() {
        Result result = run(null, "restart", "--pidfile", tempDir.resolve("x.pid").toString());

        assertEquals(2, result.exitCode);
        assertEquals("Unknown subcommand [restart]. Supported: start, stop, status.", result.errText());
    }

    // ------------------------------------------------------- pidfile 生命周期

    @Test
    @DisplayName("真实子进程：start 写出 pidfile → status 报运行中 → stop 停掉并清 pidfile")
    void pidFileLifecycleWithARealProcess() throws Exception {
        Path script = script("soak.sql", "_sleep 30\n");
        Path pidFile = tempDir.resolve("soak.pid");

        Process child = spawnDbcliStart(script, pidFile);
        Long pid = waitForPidFile(pidFile);

        assertNotNull(pid, "后台进程应当把自己的 pid 写进 pidfile");
        assertTrue(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false),
                "pidfile 里的 pid 应当是活的");

        Result status = run(null, "status", "--pidfile", pidFile.toString());
        assertEquals(0, status.exitCode, "stderr: " + status.err);
        assertEquals("Daemon is running (pid " + pid + ").", status.outText());

        Result stop = run(null, "stop", "--pidfile", pidFile.toString());
        assertEquals(0, stop.exitCode, "stderr: " + stop.err);
        assertEquals("Daemon stopped (pid " + pid + ").", stop.outText());

        assertTrue(child.waitFor(30, TimeUnit.SECONDS), "stop 之后子进程应当已经退出");
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false),
                "stop 之后 pid 不该还是活的");
        assertFalse(Files.exists(pidFile), "stop 之后 pidfile 应当被清掉");

        // 都停掉了再问一次：pidfile 已经不在了
        Result afterStop = run(null, "status", "--pidfile", pidFile.toString());
        assertEquals(1, afterStop.exitCode);
        assertEquals("PID file [" + pidFile + "] does not exist.", afterStop.errText());
    }

    @Test
    @DisplayName("pidfile 里的 pid 不是活的：status/stop 给陈旧文件提示，stop 顺手清掉它")
    void stalePidFileIsReported() throws Exception {
        Path pidFile = tempDir.resolve("stale.pid");
        long deadPid = deadProcessPid();
        new PidFile(pidFile).write(deadPid);

        Result status = run(null, "status", "--pidfile", pidFile.toString());
        assertEquals(1, status.exitCode);
        assertEquals("Daemon is not running (stale pid file [" + pidFile + "]).", status.outText());
        assertEquals("", status.err);

        Result stop = run(null, "stop", "--pidfile", pidFile.toString());
        assertEquals(1, stop.exitCode);
        assertEquals("Daemon is not running (stale pid file [" + pidFile + "]).", stop.outText());
        assertFalse(Files.exists(pidFile), "stop 应当把陈旧的 pidfile 清掉");
    }

    @Test
    @DisplayName("pidfile 在但没有可用的 pid（空文件）：说『Daemon is not running.』，不编 pid")
    void emptyPidFileIsReported() throws Exception {
        Path pidFile = script("empty.pid", "");

        Result status = run(null, "status", "--pidfile", pidFile.toString());

        assertEquals(1, status.exitCode);
        assertEquals("Daemon is not running.", status.outText());
        assertEquals("", status.err);
    }

    // ------------------------------------------------------------------ 小工具

    /** 真的起一个 dbcli 进程跑脚本（同一个 classpath 的 {@code Main}，因此不需要先打包 jar）。 */
    private Process spawnDbcliStart(Path script, Path pidFile) throws IOException {
        List<String> command = List.of(javaExecutable(), "-cp", System.getProperty("java.class.path"),
                Main.class.getName(), "start", "--execute", script.toString(),
                "--pidfile", pidFile.toString());
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(tempDir.toFile());
        builder.redirectOutput(tempDir.resolve("child.out").toFile());
        builder.redirectError(tempDir.resolve("child.err").toFile());
        Process child = builder.start();
        children.add(child);
        return child;
    }

    /** 等 pidfile 出现（最多 30 秒：冷启动一个 JVM 通常不到 1 秒，给足余量）。 */
    private Long waitForPidFile(Path pidFile) throws InterruptedException {
        PidFile file = new PidFile(pidFile);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            Long pid = file.read();
            if (pid != null) {
                return pid;
            }
            Thread.sleep(50);
        }
        return null;
    }

    /** 起一个立刻退出的子进程，拿到一个**确定已经死掉**的 pid（用于陈旧 pidfile 场景）。 */
    private long deadProcessPid() throws IOException, InterruptedException {
        // 用 `java -version`：不需要 classpath，必定立刻以 0 退出（本测试只借它拿一个已死的 pid）
        Process dead = new ProcessBuilder(javaExecutable(), "-version")
                .redirectOutput(tempDir.resolve("dead.out").toFile())
                .redirectError(tempDir.resolve("dead.err").toFile())
                .start();
        assertTrue(dead.waitFor(30, TimeUnit.SECONDS), "辅助进程应当很快结束");
        assertEquals(0, dead.exitValue());
        return dead.pid();
    }

    private static String javaExecutable() {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        return Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
    }
}
