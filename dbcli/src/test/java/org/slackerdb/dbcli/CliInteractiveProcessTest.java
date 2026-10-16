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
 * {@code --interactive} 的**真进程**端到端测试：把命令串当"键盘输入"喂给一个真的 dbcli 子进程，
 * 看它真的跑了一遍控制台主循环（JLine 的真 {@code LineReader}，无终端时是 dumb 终端形态）。
 *
 * <h2>为什么必须起真进程</h2>
 * <p>控制台平时只有 {@code System.console() != null} 才进得去，而 surefire / CI 里永远是 null
 * ——这正是 {@code --interactive} 存在的理由。这里刻意**不做进程内注入**
 * （{@code Cli.setLineSource} 那条路已由 {@code CliConsoleModeTest} 覆盖），而是：
 * {@code java -cp <当前 classpath> org.slackerdb.dbcli.Main --interactive < cmds.txt}，
 * 于是"真的取行链路 + 真的终端构造 + 真的进程退出码"都被跑到。</p>
 *
 * <h2>三条纪律，逐条断言</h2>
 * <ol>
 *   <li><b>stdout 只放数据</b>：提示符、横幅、行回显、错误一律不许出现在 stdout（§3.7）——
 *       连"精确等于"都断言，不只是"不含提示符"；</li>
 *   <li>提示符（主提示符 {@code dbcli> } 与续行 {@code    > }）走 stderr；</li>
 *   <li>横幅走 stderr，且 {@code --nologo} 能关掉它。</li>
 * </ol>
 *
 * <p>脚本只用不需要数据库的命令（{@code _SET}/{@code _ECHO}/{@code _ASSERT}/{@code _EXIT}），
 * 所以这是 hermetic 的：不连库、不碰网络。</p>
 *
 * <h2>为什么子进程的工作目录与输出都在 {@code target} 下，而不是 {@code @TempDir}</h2>
 * <p>与 {@code CliDaemonTest} 是同一个 Windows 坑：{@code Process.destroyForcibly()} 只作用于
 * **直接子进程**，被 {@code cmd}/{@code sh} 拉起的孙进程会变成孤儿，继续攥着重定向文件（乃至工作目录）
 * 的句柄 —— 于是 JUnit 清理 {@code @TempDir} 时报 {@code Failed to delete temp directory}，
 * 一个与用例结论毫无关系的失败。这里的对策：</p>
 * <ol>
 *   <li>子进程的工作目录、stdin 文件、stdout/stderr 全部落在 {@code target/dbcli-interactive-test/}
 *       （构建目录，每次用例开始前清空），{@code @TempDir} 与子进程再无句柄关系；</li>
 *   <li>收尾**一律树杀 + 等退出**（{@link ProcessTree#kill} 含 {@code ProcessHandle.descendants()}），
 *       正常结束、断言失败、超时三条路都走同一段收尾。</li>
 * </ol>
 */
class CliInteractiveProcessTest {

    /** 子进程的等待上限：真 JVM 启动 + 跑几行命令，正常远低于它。 */
    private static final long PROCESS_TIMEOUT_MILLIS = 60_000L;

    /** 树杀之后等进程真的消失的上限。 */
    private static final long PROCESS_EXIT_WAIT_SECONDS = 10L;

    /** 子进程产物目录（{@code dbcli/target/dbcli-interactive-test}，见类注释）。 */
    private static final Path OUTPUT_DIR = targetDirectory().resolve("dbcli-interactive-test");

    @BeforeEach
    void prepareOutputDirectory() throws IOException {
        // 从干净目录开始：旧的 stdout/stderr 会污染本用例的断言
        deleteRecursively(OUTPUT_DIR);
        Files.createDirectories(OUTPUT_DIR);
    }

    @AfterEach
    void cleanOutputDirectory() {
        // 留下的只是一次运行的现场（target 下，mvn clean 会清）；真正要保证的是"不留活着的子进程"，
        // 那件事由 run() 的 finally 负责（无论走哪条退出路径）
        deleteRecursively(OUTPUT_DIR);
    }

    /** 控制台进程的产物：stdout 与 stderr **分开**收（这条纪律要求它们不可能混在一起看）。 */
    private record Result(int exitCode, String stdout, String stderr) {
    }

    /**
     * 用"重定向的标准输入"跑一个真实 dbcli 进程。
     *
     * @param commands 逐行输入（模拟键盘敲进去的每一行）
     * @param args     额外的命令行参数（调用方负责带上 {@code --interactive}）
     */
    private Result run(List<String> commands, String... args) throws Exception {
        Path input = OUTPUT_DIR.resolve("console-input.txt");
        Files.writeString(input, commands.isEmpty() ? "" : String.join("\n", commands) + "\n");
        Path stdout = OUTPUT_DIR.resolve("console-stdout.txt");
        Path stderr = OUTPUT_DIR.resolve("console-stderr.txt");

        List<String> command = new ArrayList<>(List.of(
                JvmLauncher.javaExecutable(),
                "-cp", System.getProperty("java.class.path", "."),
                Main.class.getName()));
        command.addAll(List.of(args));

        Process process = new ProcessBuilder(command)
                // 工作目录 + 三路重定向全在 target 下：子进程即使变成孤儿，攥住的也不是 @TempDir（见类注释）
                .directory(OUTPUT_DIR.toFile())
                .redirectInput(input.toFile())
                .redirectOutput(stdout.toFile())
                .redirectError(stderr.toFile())
                .start();
        try {
            if (!process.waitFor(PROCESS_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                fail("dbcli 控制台进程没有在 " + PROCESS_TIMEOUT_MILLIS + " 毫秒内结束");
            }
            return new Result(process.exitValue(), readLenient(stdout), readLenient(stderr));
        } finally {
            // 正常结束 / 断言失败 / 超时：都从这里收尾，树杀 + 等退出，绝不留孤儿
            killAndWait(process);
        }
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
                    // 有进程还攥着句柄时会走到这里：不影响用例结论（mvn clean 会收拾）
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
     * 而 dbcli 只承诺数据本身是 UTF-8。本用例断言的片段全是 ASCII，因此把解不出来的字节替换掉即可，
     * 不必为了测试去改子进程的编码设置（那会掩盖"真实环境里编码是什么样"这件事）。</p>
     */
    private static String readLenient(Path file) throws Exception {
        byte[] bytes = Files.readAllBytes(file);
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        return decoder.decode(ByteBuffer.wrap(bytes)).toString();
    }

    @Test
    @DisplayName("真进程 + 管道输入：控制台主循环跑通（多行续行、_SET/_ECHO/_ASSERT），stdout 只有数据")
    void consoleMainLoopKeepsStdoutClean() throws Exception {
        Result result = run(List.of(
                "_set @who world",
                "_echo title",
                "hello {{who}}",
                "echo off",
                "_assert 1 = 1;",
                "_exit 0"),
                "--interactive", "--nologo");

        assertEquals(0, result.exitCode(), "stderr:\n" + result.stderr() + "\nstdout:\n" + result.stdout());
        // stdout 精确等于"数据 + 状态行"：没有提示符、没有横幅、没有行回显
        assertEquals("hello world\nAssert successful.\n", result.stdout(),
                "stdout 里只能有数据与状态行");
        // 提示符走 stderr：第一行是主提示符，`_echo title` 那条语句跨行 → 续行提示符
        assertTrue(result.stderr().contains("dbcli> "), "主提示符应当在 stderr:\n" + result.stderr());
        assertTrue(result.stderr().contains("   > "), "续行提示符应当在 stderr:\n" + result.stderr());
        assertFalse(result.stderr().contains("Interactive console."),
                "--nologo 时不该有横幅:\n" + result.stderr());
    }

    @Test
    @DisplayName("对照：不加 --interactive 时同一份输入被当**脚本**读（不出现任何提示符）")
    void pipedStdinWithoutInteractiveIsStillAScript() throws Exception {
        List<String> commands = List.of(
                "_set @who world",
                "_echo title",
                "hello {{who}}",
                "echo off",
                "_assert 1 = 1;");
        Result script = run(commands);

        assertEquals(0, script.exitCode(), script.stderr());
        assertEquals("hello world\nAssert successful.\n", script.stdout());
        assertFalse(script.stdout().contains("dbcli> "), "脚本形态不该有提示符");
        assertFalse(script.stderr().contains("dbcli> "),
                "脚本形态不该有提示符（stderr）:\n" + script.stderr());
    }

    @Test
    @DisplayName("语法错误之后控制台不退出：错误走 stderr，后续行照常执行")
    void syntaxErrorKeepsTheConsoleAlive() throws Exception {
        Result result = run(List.of(
                "_bogus_command 1;",
                "_assert 1 = 1;",
                "_echo t",
                "after-error",
                "echo off",
                "_exit 0"),
                "--interactive", "--nologo");

        assertEquals(1, result.exitCode(),
                "有错误时 `_exit 0` 掩盖不了（与批处理同一口径），stderr:\n" + result.stderr());
        assertTrue(result.stdout().contains("after-error"),
                "错误之后的输入必须继续执行:\n" + result.stdout());
        assertTrue(result.stdout().contains("Assert successful."), result.stdout());
        assertTrue(result.stderr().contains("Unknown command [_bogus_command]"),
                "错误必须走 stderr:\n" + result.stderr());
        assertFalse(result.stdout().contains("Unknown command"), "错误不许进 stdout:\n" + result.stdout());
    }

    @Test
    @DisplayName("退出码：`_exit n` 给 n；EOF（Ctrl-D 语义）给 0")
    void exitCodeFollowsExitCommandAndEof() throws Exception {
        Result explicit = run(List.of("_assert 1 = 1;", "_exit 7"), "--interactive", "--nologo");
        assertEquals(7, explicit.exitCode(), explicit.stderr());
        assertEquals("Assert successful.\n", explicit.stdout());

        Result eof = run(List.of("_assert 1 = 1;"), "--interactive", "--nologo");
        assertEquals(0, eof.exitCode(), "输入耗尽（EOF / Ctrl-D）应当正常收尾:\n" + eof.stderr());
        assertEquals("Assert successful.\n", eof.stdout());
    }

    @Test
    @DisplayName("横幅：只打印客户端名字（不带版本/构建时间），默认走 stderr，--nologo 关掉它")
    void bannerGoesToStderrUnlessNoLogo() throws Exception {
        Result withBanner = run(List.of(), "--interactive");
        Result withoutBanner = run(List.of(), "--interactive", "--nologo");

        assertEquals(0, withBanner.exitCode());
        assertEquals("", withBanner.stdout(), "横幅与提示符都不许进 stdout");
        assertTrue(withBanner.stderr().contains("Interactive console."),
                "默认应当打印横幅（stderr）:\n" + withBanner.stderr());
        assertTrue(withBanner.stderr().contains("dbcli> "), withBanner.stderr());
        // 横幅只有名字：版本串（细粒度版本带 "+<构建时刻>"，也可能带 "-<提交>"）绝不能出现在这里
        assertTrue(withBanner.stderr().contains("dbcli (SlackerDB command line client)"),
                "横幅第一行应是客户端名字:\n" + withBanner.stderr());
        assertFalse(withBanner.stderr().contains("Build Time"),
                "横幅里不该有 Build Time:\n" + withBanner.stderr());
        assertFalse(withBanner.stderr().contains("+"),
                "横幅里不该有细粒度版本串:\n" + withBanner.stderr());
        assertFalse(withBanner.stderr().contains("0.2.1"),
                "横幅里不该有 project version:\n" + withBanner.stderr());

        assertEquals(0, withoutBanner.exitCode());
        assertEquals("", withoutBanner.stdout());
        assertFalse(withoutBanner.stderr().contains("Interactive console."),
                "--nologo 必须关掉横幅:\n" + withoutBanner.stderr());
    }

    @Test
    @DisplayName("--interactive 与 --execute 互斥：参数错误（退出码 2），两个通道都不误报")
    void interactiveCannotBeCombinedWithExecute() throws Exception {
        Result result = run(List.of(), "--interactive", "--execute", "no-such-script.sql");

        assertEquals(2, result.exitCode(), "stderr:\n" + result.stderr());
        assertEquals("", result.stdout(), "参数错误不该往数据通道写东西");
        assertTrue(result.stderr().contains("--interactive cannot be combined with --execute."),
                result.stderr());
    }
}
