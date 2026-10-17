package org.slackerdb.dbcli;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slackerdb.dbcli.job.ProcessTree;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * **真进程**端到端测试：起一个真的 dbcli 子进程，跑几条只依赖引擎的命令。
 *
 * <h2>为什么必须起真进程</h2>
 * <p>进程内测试（{@code CliSmokeTest}/{@code CliConsoleModeTest}…）用的是注入的
 * {@code PrintWriter}/stdin，验不到"真进程的 stdin 重定向 + 真退出码 + 真 argv 解析"。
 * 这里刻意不做进程内注入：{@code java -cp <当前 classpath> org.slackerdb.dbcli.Main …}，
 * 于是"stdin 是管道还是终端""退出码怎么落回操作系统"都被真的跑到。</p>
 *
 * <h2>为什么这里不再有"控制台真进程"测试</h2>
 * <p>控制台只在 {@code System.console() != null}（或进程内注入了取行来源）时才进入，
 * 而 {@code --interactive} 已经删除；重定向 stdin/stdout 起出来的子进程永远拿不到
 * {@code System.console()}，因此"真进程里的控制台"无法在不引入 PTY 的前提下验证。
 * 控制台行为改由 {@code repl.InteractiveConsoleTest}（直接跑主循环）与
 * {@code CliConsoleModeTest}（注入取行来源走 CLI 全链路）覆盖 ——
 * 它们验的是同一条执行路径，只是不经过"操作系统给的控制台"。</p>
 *
 * <h2>为什么子进程的工作目录与输出都在 {@code target} 下，而不是 {@code @TempDir}</h2>
 * <p>与 {@code CliDaemonTest} 同一条 Windows 事实：{@code Process.destroyForcibly()} 只作用于
 * **直接子进程**，被 {@code cmd}/{@code sh} 拉起的孙进程会变成孤儿，继续攥着重定向文件（乃至工作目录）
 * 的句柄 —— 于是 JUnit 清理 {@code @TempDir} 时报 {@code Failed to delete temp directory}，
 * 一个与测试结论毫无关系的失败。对策：</p>
 * <ol>
 *   <li>子进程的工作目录、stdin 文件、stdout/stderr 全部落在 {@code target/dbcli-process-test/}
 *       （构建目录，每次测试开始前清空），{@code @TempDir} 与子进程再无句柄关系；</li>
 *   <li>收尾**一律树杀 + 等退出**（{@link ProcessTree#kill} 含 {@code ProcessHandle.descendants()}），
 *       正常结束、断言失败、超时三条路都走同一段收尾。</li>
 * </ol>
 */
class CliRealProcessTest {

    /** 子进程的等待上限：真 JVM 启动 + 跑几行命令，正常远低于它。 */
    private static final long PROCESS_TIMEOUT_MILLIS = 60_000L;

    /** 树杀之后等进程真的消失的上限。 */
    private static final long PROCESS_EXIT_WAIT_SECONDS = 10L;

    /** 子进程产物目录（{@code dbcli/target/dbcli-process-test}，见类注释）。 */
    private static final Path OUTPUT_DIR = targetDirectory().resolve("dbcli-process-test");

    /** 细粒度版本形状：发行版本 + 构建时刻，**不含任何 git 信息**。 */
    private static final String FINE_GRAINED_VERSION = "\\d+\\.\\d+\\.\\d+\\+\\d{8}\\.\\d{6}";

    @BeforeEach
    void prepareOutputDirectory() throws IOException {
        // 从干净目录开始：旧的 stdout/stderr 会污染本测试的断言
        deleteRecursively(OUTPUT_DIR);
        Files.createDirectories(OUTPUT_DIR);
    }

    @AfterEach
    void cleanOutputDirectory() {
        deleteRecursively(OUTPUT_DIR);
    }

    /** 一次真进程运行的结果：stdout 与 stderr **分开**收（这条纪律要求它们不可能混在一起看）。 */
    private record Result(int exitCode, String stdout, String stderr) {
    }

    /** 用"重定向的标准输入"跑一个真实 dbcli 进程。 */
    private Result run(String stdinText, String... args) throws Exception {
        Path input = OUTPUT_DIR.resolve("process-input.txt");
        Files.writeString(input, stdinText == null ? "" : stdinText);
        Path stdout = OUTPUT_DIR.resolve("process-stdout.txt");
        Path stderr = OUTPUT_DIR.resolve("process-stderr.txt");

        List<String> command = new ArrayList<>(List.of(
                JvmLauncher.javaExecutable(),
                "-cp", System.getProperty("java.class.path", "."),
                Main.class.getName()));
        command.addAll(List.of(args));

        Process process = new ProcessBuilder(command)
                .directory(OUTPUT_DIR.toFile())
                .redirectInput(input.toFile())
                .redirectOutput(stdout.toFile())
                .redirectError(stderr.toFile())
                .start();
        try {
            if (!process.waitFor(PROCESS_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                fail("dbcli 进程没有在 " + PROCESS_TIMEOUT_MILLIS + " 毫秒内结束");
            }
            return new Result(process.exitValue(), readLenient(stdout), readLenient(stderr));
        } finally {
            // 正常结束 / 断言失败 / 超时：都从这里收尾，树杀 + 等退出，绝不留孤儿
            killAndWait(process);
        }
    }

    /** 把脚本文本写进 {@link #OUTPUT_DIR}（子进程的工作目录就是它）。 */
    private static Path write(String name, String text) throws IOException {
        Path file = OUTPUT_DIR.resolve(name);
        Files.writeString(file, text);
        return file;
    }

    /**
     * 树杀并等进程真的退出（已经结束的进程立即返回）。
     *
     * <p>只 {@code destroyForcibly()} 直接子进程是不够的：Windows 上它的后代（{@code cmd}/{@code sh}
     * 拉起的那些）会活下来并继续攥住重定向文件的句柄。</p>
     */
    private static void killAndWait(Process process) {
        ProcessTree.kill(process);
        try {
            if (!process.waitFor(PROCESS_EXIT_WAIT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** 本模块的构建目录（{@code dbcli/target}）：由 classes 目录反推，不依赖 surefire 的工作目录。 */
    private static Path targetDirectory() {
        try {
            Path location = Path.of(Main.class.getProtectionDomain().getCodeSource()
                    .getLocation().toURI());
            if (Files.isDirectory(location) && "classes".equals(String.valueOf(location.getFileName()))) {
                return location.getParent();
            }
        } catch (Exception ignored) {
            // 从 jar 里跑测试这类非常规形态：退回相对路径
        }
        return Path.of("target").toAbsolutePath();
    }

    /** 递归删目录（幂等；删不掉不算失败——它只是构建目录里的中间产物）。 */
    private static void deleteRecursively(Path directory) {
        if (!Files.exists(directory)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 有进程还攥着句柄时会走到这里：不影响测试结论（mvn clean 会收拾）
                }
            }
        } catch (IOException ignored) {
            // 同上
        }
    }

    /**
     * 宽松地按 UTF-8 读子进程的输出文件。
     *
     * <p>子进程是独立 JVM：它写 stdout/stderr 用的是**平台默认字符集**（本机是 GBK），
     * 而 dbcli 只承诺数据本身是 UTF-8。本测试断言的片段全是 ASCII，因此把解不出来的字节替换掉即可，
     * 不必为了测试去改子进程的编码设置（那会掩盖"真实环境里编码是什么样"这件事）。</p>
     */
    private static String readLenient(Path file) throws Exception {
        byte[] bytes = Files.readAllBytes(file);
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        return decoder.decode(ByteBuffer.wrap(bytes)).toString();
    }

    // ------------------------------------------------------------------ 用例

    @Test
    @DisplayName("管道 stdin（非终端）：被当**脚本**读，stdout 只有数据，没有提示符/横幅")
    void pipedStdinIsReadAsAScript() throws Exception {
        Result result = run("""
                _set @who world
                _echo title
                hello {{who}}
                echo off
                _assert 1 = 1;
                """);

        assertEquals(0, result.exitCode(), "stderr:\n" + result.stderr());
        assertEquals("hello world\nAssert successful.\n", result.stdout(),
                "stdout 里只能有数据与状态行");
        assertFalse(result.stdout().contains("dbcli> "), "脚本形态不该有提示符");
        assertFalse(result.stderr().contains("dbcli> "),
                "脚本形态不该有提示符（stderr）:\n" + result.stderr());
        assertFalse(result.stderr().contains("Interactive console."),
                "脚本形态不该有横幅:\n" + result.stderr());
    }

    @Test
    @DisplayName("真进程 --version：两行、细粒度版本里没有 git 信息（无 -<提交>、无 -dirty）")
    void versionHasNoGitInformation() throws Exception {
        Result result = run("", "--version");

        assertEquals(0, result.exitCode(), result.stderr());
        String[] lines = result.stdout().split("\\R");
        assertEquals(2, lines.length, "版本输出正好两行:\n" + result.stdout());
        assertTrue(lines[0].matches("\\[CLIENT\\] VERSION: " + FINE_GRAINED_VERSION),
                "版本串必须是 <project.version>+<yyyyMMdd.HHmmss>，实际: " + lines[0]);
        assertFalse(lines[0].contains("-dirty"), lines[0]);
        assertFalse(lines[0].matches(".*\\+\\d{8}\\.\\d{6}-.*"),
                "版本串不该再追加 git 短提交: " + lines[0]);
        assertTrue(lines[1].matches("\\[CLIENT\\] Build Time: \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"),
                lines[1]);
    }

    @Test
    @DisplayName("真进程 --help：没有 --interactive、没有子命令、没有已删除的选项")
    void helpHasNoRemovedFeatures() throws Exception {
        Result result = run("", "--help");

        assertEquals(0, result.exitCode(), result.stderr());
        String help = result.stdout();
        assertTrue(help.contains("--daemon"), help);
        assertTrue(help.contains("--pidfile"), help);
        assertTrue(help.contains("--logfile"), help);
        for (String gone : new String[] {"--interactive", "--logfile-timing", "start|stop|status",
                "Subcommand", "--selftest"}) {
            assertFalse(help.contains(gone), "帮助里不得再出现 [" + gone + "]:\n" + help);
        }
    }

    @Test
    @DisplayName("真进程：_connect 带 jdbc:slackerdb: 前缀被明确拒绝（可读文案 + 退出 1）")
    void connectRejectsTheJdbcPrefix() throws Exception {
        Path script = write("prefix.sql", "_connect jdbc:slackerdb://127.0.0.1:43175/db1\n");

        Result result = run(null, "--execute", script.toString());

        assertEquals(1, result.exitCode(), result.stdout());
        assertTrue(result.stderr().contains(
                        "Do not use the jdbc:slackerdb: prefix in _connect; "
                                + "write <host>[:<port>][/<service>]."),
                "实际 stderr:\n" + result.stderr());
        assertEquals("", result.stdout(), "错误语句不该往数据通道写东西");
    }

    @Test
    @DisplayName("真进程：_connect /mem 已从语法删除（解析即失败 + 退出 1，IR/文案里没有本地内存库）")
    void connectLocalMemoryIsGone() throws Exception {
        Path script = write("mem.sql", "_connect /mem\n");

        Result result = run(null, "--execute", script.toString());

        assertEquals(1, result.exitCode(), result.stdout());
        // 语法里不再有 connectlocal 备选：`/` 在 CONNECT 之后就是语法错误（如实报出，不静默）
        assertTrue(result.stderr().contains("line1:9"), "应当是解析错误: " + result.stderr());
        assertTrue(result.stderr().contains("mismatched input '/'"), result.stderr());
        assertFalse(result.stderr().contains("local service"), "不该再有本地服务分支: " + result.stderr());
        assertEquals("", result.stdout(), "解析失败的语句不产出数据");
    }

    @Test
    @DisplayName("真进程：_job wait 不写 timeout 就一直等，被 _job timer 放行后继续（不是 300 秒后超时）")
    void jobWaitWithoutTimeoutWaitsUntilTheTimerReleasesIt() throws Exception {
        // 作业脚本：先到屏障前等（不写 timeout），放行后打印一行
        write("gate-child.sql", "_job wait TIMER:GO\n_echo t\nchild-passed-the-gate\necho off\n");
        Path parent = write("gate-parent.sql", """
                _job jobmanager on
                _job create CHILD script=gate-child.sql
                _job start CHILD
                _job timer GO
                _job wait CHILD
                _job jobmanager off
                """);

        Result result = run(null, "--execute", parent.toString());

        assertEquals(0, result.exitCode(), "stderr:\n" + result.stderr() + "\nstdout:\n" + result.stdout());
        assertTrue(result.stdout().contains("Job [CHILD] finished with exit code 0."),
                "无限等待应当被放行后正常返回:\n" + result.stdout());
        // 作业自己的输出在 <作业名>.out 里（工作目录 = 父脚本所在目录）
        String childOut = Files.readString(OUTPUT_DIR.resolve("CHILD.out"), StandardCharsets.UTF_8);
        assertTrue(childOut.contains("child-passed-the-gate"), childOut);
    }
}
