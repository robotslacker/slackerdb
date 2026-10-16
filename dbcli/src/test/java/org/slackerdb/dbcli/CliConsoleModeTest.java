package org.slackerdb.dbcli;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.dbcli.repl.ScriptedLineSource;
import picocli.CommandLine;

import java.io.ByteArrayInputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M1 验收第 4 条："交互式与批处理行为一致"（docs/dbcli-design.md §7.2）。
 *
 * <p>做法是把**同一个脚本**用两种方式跑：{@code --execute <file>} 与"把文件的每一行逐行喂给控制台"
 * （通过 {@code Cli.setLineSource} 注入预置输入行，因此不需要 TTY），然后逐字节比较：</p>
 * <ol>
 *   <li>stdout（数据通道）；</li>
 *   <li>{@code --logfile} 内容（{@code --logfile-timing=false} 关掉唯一天然变化的耗时列）；</li>
 *   <li>stderr（错误通道）与退出码。</li>
 * </ol>
 *
 * <p>脚本只用不需要数据库的命令，因此这是 hermetic 的；真实 SQL 的行为一致性由 gated 的
 * {@code ScriptEngineIntegrationTest} 覆盖。</p>
 */
class CliConsoleModeTest {

    @TempDir
    Path tempDir;

    /** 两种跑法都要能逐字节比对的最小脚本（含数据行、状态行、错误、多行语句与一行多语句）。 */
    private static final String SCRIPT = """
            _set @who world
            _echo title
            hello {{who}}
            echo off
            _assert 1 = 1;
            _assert 1 = 2, check
            _assert 2 = 2; _assert 3 = 3;
            """;

    private static final class Result {
        final String out;
        final String err;
        final int exitCode;
        final Path logFile;

        Result(String out, String err, int exitCode, Path logFile) {
            this.out = out;
            this.err = err;
            this.exitCode = exitCode;
            this.logFile = logFile;
        }

        String log() throws Exception {
            return Files.readString(logFile);
        }
    }

    /** 批处理：把脚本写成文件再 {@code --execute}。 */
    private Result runBatch(String script, String... extra) throws Exception {
        Path file = tempDir.resolve("parity.sql");
        Files.writeString(file, script);
        Path log = tempDir.resolve("batch.log");
        List<String> args = new ArrayList<>(List.of("--execute", file.toString(),
                "--logfile", log.toString(), "--logfile-timing=false"));
        args.addAll(List.of(extra));
        return run(args, null);
    }

    /** 交互式：把同一个脚本按行喂给控制台（注入取行来源，不需要 TTY）。 */
    private Result runConsole(String script, String... extra) {
        Path log = tempDir.resolve("console.log");
        List<String> args = new ArrayList<>(List.of(
                "--logfile", log.toString(), "--logfile-timing=false", "--nologo"));
        args.addAll(List.of(extra));
        return run(args, scriptedLines(script));
    }

    /** 脚本文本 → 逐行输入（文本块结尾的换行不算一行，与批处理的切行口径一致）。 */
    private static ScriptedLineSource scriptedLines(String script) {
        List<String> lines = List.of(script.split("\n", -1));
        int end = lines.get(lines.size() - 1).isEmpty() ? lines.size() - 1 : lines.size();
        return new ScriptedLineSource(lines.subList(0, end));
    }

    private Result run(List<String> args, ScriptedLineSource lines) {
        Cli cli = new Cli();
        cli.setStdin(new ByteArrayInputStream(new byte[0]));
        if (lines != null) {
            cli.setLineSource(lines);
        }
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine commandLine = new CommandLine(cli);
        commandLine.setOut(new PrintWriter(out, true));
        commandLine.setErr(new PrintWriter(err, true));
        // 先执行再取字符串：否则拿到的是执行前的空流
        int exitCode = commandLine.execute(args.toArray(String[]::new));
        Path logFile = Path.of(args.get(args.indexOf("--logfile") + 1));
        return new Result(out.toString(), err.toString(), exitCode, logFile);
    }

    @Test
    @DisplayName("同一脚本：控制台的 stdout / stderr / 退出码与 --execute 完全一致")
    void consoleMatchesBatchStdoutStderrAndExitCode() throws Exception {
        Result batch = runBatch(SCRIPT);
        Result console = runConsole(SCRIPT);

        assertEquals(batch.out, console.out, "stdout 必须逐字节一致");
        assertEquals(batch.err, console.err, "stderr 必须逐字节一致");
        assertEquals(batch.exitCode, console.exitCode);
        assertEquals(1, batch.exitCode, "脚本里有失败断言，退出码应为 1");
        assertTrue(batch.out.contains("hello world"), batch.out);
        assertTrue(batch.out.contains("Assert [check] fail."), batch.out);
    }

    @Test
    @DisplayName("同一脚本：--logfile 内容逐字节一致（关掉耗时列）")
    void consoleMatchesBatchLogFile() throws Exception {
        Result batch = runBatch(SCRIPT);
        Result console = runConsole(SCRIPT);

        assertEquals(batch.log(), console.log(), "--logfile 内容必须逐字节一致");
        assertTrue(batch.log().startsWith(
                "#dbcli-log-v1\tseq\ttype\ttext\tstatus\terrorCode\telapsedMs\n"), batch.log());
        // 6 条语句：_set / _echo / _assert / _assert / 一行两条 _assert
        assertTrue(batch.log().contains("\tASSERT\t_assert 1 = 2, check\tERROR\t1\t-"), batch.log());
        assertTrue(batch.log().contains("\tECHO\t"), batch.log());
        assertTrue(batch.log().contains("\tSET\t_set @who world\tOK\t0\t-"), batch.log());
    }

    @Test
    @DisplayName("默认（带耗时列）：两种跑法只差最后一列")
    void timingColumnIsTheOnlyDifference() throws Exception {
        Path file = tempDir.resolve("timing.sql");
        Files.writeString(file, SCRIPT);
        Path batchLog = tempDir.resolve("batch-timing.log");
        Path consoleLog = tempDir.resolve("console-timing.log");

        run(List.of("--execute", file.toString(), "--logfile", batchLog.toString()), null);
        run(List.of("--logfile", consoleLog.toString(), "--nologo"), scriptedLines(SCRIPT));

        List<String> batchLines = List.of(Files.readString(batchLog).split("\n", -1));
        List<String> consoleLines = List.of(Files.readString(consoleLog).split("\n", -1));

        assertEquals(batchLines.size(), consoleLines.size());
        for (int index = 1; index < batchLines.size(); index++) {
            assertEquals(dropLastColumn(batchLines.get(index)), dropLastColumn(consoleLines.get(index)),
                    "第 " + (index + 1) + " 行只应差耗时列");
        }
        assertTrue(batchLines.get(1).matches(".*\\t[0-9]+$"), batchLines.get(1));
    }

    private static String dropLastColumn(String line) {
        int lastTab = line.lastIndexOf('\t');
        return lastTab < 0 ? line : line.substring(0, lastTab);
    }

    @Test
    @DisplayName("控制台：--nologo 才不打印横幅，横幅只走 stderr 且只有客户端名字")
    void nologoControlsTheBanner() {
        Result withBanner = run(List.of("--logfile", tempDir.resolve("a.log").toString()),
                new ScriptedLineSource(List.of()));
        Result withoutBanner = run(List.of("--nologo", "--logfile", tempDir.resolve("b.log").toString()),
                new ScriptedLineSource(List.of()));

        assertTrue(withBanner.err.contains("Interactive console."), withBanner.err);
        assertFalse(withoutBanner.err.contains("Interactive console."), withoutBanner.err);
        // 横幅只有名字：不带 project version、不带构建日期（版本信息只从 --version 取）
        assertTrue(withBanner.err.contains("dbcli (SlackerDB command line client)"), withBanner.err);
        assertFalse(withBanner.err.contains("Build Time"), withBanner.err);
        assertFalse(withBanner.err.contains("+"), withBanner.err);
        assertFalse(withBanner.err.contains("0.2.1"), withBanner.err);
        // 横幅与提示符都不进 stdout
        assertEquals("", withBanner.out);
        assertEquals("", withoutBanner.out);
    }

    @Test
    @DisplayName("控制台：_EXIT n 结束控制台并以 n 退出（批处理同码），日志也一致")
    void consoleHonoursExitCode() throws Exception {
        String script = "_assert 1 = 1;\n_exit 7\n";

        Result batch = runBatch(script);
        Result console = runConsole(script);

        assertEquals(7, batch.exitCode);
        assertEquals(7, console.exitCode);
        assertEquals(batch.out, console.out);
        assertEquals(batch.log(), console.log());
    }

    @Test
    @DisplayName("控制台：_SET 设置的变量在同一会话的后续行里可见（与批处理一致的跨语句状态）")
    void consoleKeepsStateBetweenLines() {
        Result console = run(List.of("--nologo", "--logfile", tempDir.resolve("state.log").toString(),
                        "--var", "K=from-option"),
                new ScriptedLineSource(List.of("_set @K from-script",
                        "_echo t", "K={{K}}", "echo off")));

        assertEquals(0, console.exitCode);
        assertTrue(console.out.contains("K=from-script"), console.out);
    }
}
