package org.slackerdb.dbcli;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayInputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code --logfile} 的命令行级测试：日志与 stdout 分离、列形状、耗时开关、错误路径。
 *
 * <p>日志格式本身的契约在 {@code report.StatementLogTest}；
 * "交互式与批处理日志一致"在 {@code CliConsoleModeTest}。这里管的是**接线**：
 * 选项 → 文件 → 每条语句一行，且不改变 stdout/退出码。</p>
 */
class CliLogfileTest {

    @TempDir
    Path tempDir;

    private static final class Result {
        final String out;
        final String err;
        final int exitCode;

        Result(String out, String err, int exitCode) {
            this.out = out;
            this.err = err;
            this.exitCode = exitCode;
        }
    }

    private Result run(String... args) {
        Cli cli = new Cli();
        cli.setStdin(new ByteArrayInputStream(new byte[0]));
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine commandLine = new CommandLine(cli);
        commandLine.setOut(new PrintWriter(out, true));
        commandLine.setErr(new PrintWriter(err, true));
        // 先执行再取字符串：否则拿到的是执行前的空流
        int exitCode = commandLine.execute(args);
        return new Result(out.toString(), err.toString(), exitCode);
    }

    @Test
    @DisplayName("--logfile：日志写文件，stdout 仍然只有数据（与不带 --logfile 的跑法逐字节一致）")
    void logFileDoesNotChangeStdout() throws Exception {
        Path script = tempDir.resolve("data.sql");
        Files.writeString(script, "_echo t\nhello\necho off\n_assert 1 = 1;\n");
        Path log = tempDir.resolve("run.log");

        Result plain = run("--execute", script.toString());
        Result logged = run("--execute", script.toString(), "--logfile", log.toString());

        assertEquals(plain.out, logged.out, "stdout 不得因为开日志而变化");
        assertEquals(plain.err, logged.err);
        assertEquals(plain.exitCode, logged.exitCode);

        List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
        assertEquals("#dbcli-log-v1\tseq\ttype\ttext\tstatus\terrorCode\telapsedMs", lines.get(0));
        assertEquals(2, lines.size() - 1, "两条语句 → 两行记录: " + lines);
        assertTrue(lines.get(1).startsWith("1\tECHO\t_echo t\\nhello\\necho off\tOK\t0\t"), lines.get(1));
        assertTrue(lines.get(2).startsWith("2\tASSERT\t_assert 1 = 1;\tOK\t0\t"), lines.get(2));
    }

    @Test
    @DisplayName("--logfile-timing=false：耗时列固定 '-'（两次运行的日志因此可逐字节比对）")
    void noTimingMakesTheLogComparable() throws Exception {
        Path script = tempDir.resolve("timing.sql");
        Files.writeString(script, "_assert 1 = 1;\n");
        Path first = tempDir.resolve("first.log");
        Path second = tempDir.resolve("second.log");

        run("--execute", script.toString(), "--logfile", first.toString(), "--logfile-timing=false");
        run("--execute", script.toString(), "--logfile", second.toString(), "--logfile-timing=false");

        assertEquals(Files.readString(first), Files.readString(second));
        assertTrue(Files.readString(first).endsWith("\t-\n"), Files.readString(first));

        Path timed = tempDir.resolve("timed.log");
        run("--execute", script.toString(), "--logfile", timed.toString());
        assertTrue(Files.readString(timed).matches("(?s).*\\t[0-9]+\n"), Files.readString(timed));
    }

    @Test
    @DisplayName("--logfile 的目录不存在：stderr 报可读错误 + 退出 1，stdout 为空（脚本不跑）")
    void missingLogDirectoryIsReported() throws Exception {
        Path script = tempDir.resolve("x.sql");
        Files.writeString(script, "_assert 1 = 1;\n");

        Result result = run("--execute", script.toString(),
                "--logfile", tempDir.resolve("no-such-dir/run.log").toString());

        assertEquals(1, result.exitCode);
        assertEquals("", result.out);
        assertTrue(result.err.contains("Cannot write the log file ["), result.err);
    }

    @Test
    @DisplayName("失败的语句在日志里是 ERROR + errorCode；脚本末尾没写完的语句也算一条")
    void failuresAreLogged() throws Exception {
        Path script = tempDir.resolve("fail.sql");
        Files.writeString(script, "_assert 1 = 2, bad\nselect 1\n");
        Path log = tempDir.resolve("fail.log");

        Result result = run("--execute", script.toString(),
                "--logfile", log.toString(), "--logfile-timing=false");

        assertEquals(1, result.exitCode);
        List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
        assertTrue(lines.get(1).startsWith("1\tASSERT\t_assert 1 = 2, bad\tERROR\t1\t-"), lines.get(1));
        // 末尾没写完的语句也要留痕（type 取原文第一个词）
        assertTrue(lines.get(2).startsWith("2\tSELECT\tselect 1\tERROR\t1\t-"), lines.get(2));
        assertFalse(Files.readString(log).contains("Incomplete statement"), "日志只记列，不记错误文案");
    }

    @Test
    @DisplayName("帮助里宣传了新参数（--logfile/--logfile-timing/--reference/--profile/--selftest），且不再出现未实现字样")
    void helpListsNewOptions() {
        Result result = run("--help");

        assertEquals(0, result.exitCode);
        for (String option : new String[] {"--logfile", "--logfile-timing", "--reference",
                "--profile", "--selftest"}) {
            assertTrue(result.out.contains(option), "帮助里应有 " + option + ": " + result.out);
        }
        assertFalse(result.out.contains("not implemented yet"),
                "控制台已实现，帮助里不得再写未实现: " + result.out);
    }
}
