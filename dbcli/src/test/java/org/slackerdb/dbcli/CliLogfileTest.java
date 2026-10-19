package org.slackerdb.dbcli;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.dbcli.repl.ScriptedLineSource;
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
 * {@code --logfile} 的命令行级测试：**它写的就是这次运行的数据输出**（与 stdout 相同的内容），
 * 交互式形态下记的是当前会话的结果，并且它是 {@code --reference} 的"实际输出文件"。
 *
 * <p>脚本只用 {@code _echo}/{@code _assert} 这类不碰数据库的命令，所以整个测试没有外部依赖。</p>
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
        return run(null, args);
    }

    /** 跑一次命令行；{@code lines} 非 null 时注入控制台输入（无 TTY 也能跑控制台）。 */
    private Result run(ScriptedLineSource lines, String... args) {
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
        int exitCode = commandLine.execute(args);
        return new Result(out.toString(), err.toString(), exitCode);
    }

    private Path script(String name, String text) throws Exception {
        Path file = tempDir.resolve(name);
        Files.writeString(file, text, StandardCharsets.UTF_8);
        return file;
    }

    @Test
    @DisplayName("--logfile：内容 = 被执行语句的原文（默认 ECHO ON）+ stdout（数据 + 状态行）")
    void logFileIsStdoutPlusTheEchoedStatements() throws Exception {
        Path script = script("data.sql", "_echo t\nhello\necho off\n_assert 1 = 2, bad\n");
        Path log = tempDir.resolve("run.out");

        Result plain = run("--execute", script.toString());
        Result logged = run("--execute", script.toString(), "--logfile", log.toString());

        assertEquals(plain.out, logged.out, "stdout 不得因为 --logfile 而变化");
        assertEquals(plain.err, logged.err, "错误仍只走 stderr");
        assertEquals(plain.exitCode, logged.exitCode);
        assertEquals(1, logged.exitCode, "脚本里有失败断言");
        // 日志 = 被执行的语句原文（ECHO ON，`_echo` 文本块除外）+ 这次运行的数据输出
        assertEquals("hello\n_assert 1 = 2, bad\nAssert [bad] fail.\n",
                Files.readString(log, StandardCharsets.UTF_8),
                "--logfile = 回显的语句（在它自己的输出之前）+ stdout");
        assertEquals("hello\nAssert [bad] fail.\n", logged.out, "stdout 里没有回显");
        assertTrue(Files.readString(log).contains("hello"), Files.readString(log));
        // 断言失败的状态行本身是 stdout 契约的一部分，因此也在数据输出里（错误另有一份走 stderr）
        assertTrue(Files.readString(log).contains("Assert [bad] fail."), Files.readString(log));
    }

    @Test
    @DisplayName("--logfile 与 --reference 同时给出：日志就是比对对象，一致 → 退出 0 + .suc/.rpt")
    void logFileIsTheActualOutputForReference() throws Exception {
        Path script = script("match.sql", "_echo t\nalpha\nbeta\necho off\n");
        Path log = tempDir.resolve("actual.out");
        Path reference = tempDir.resolve("match.ref");
        Files.writeString(reference, "alpha\nbeta\n", StandardCharsets.UTF_8);

        Result result = run("--execute", script.toString(),
                "--logfile", log.toString(), "--reference", reference.toString());

        assertEquals(0, result.exitCode, "stderr: " + result.err);
        assertEquals("alpha\nbeta\n", result.out);
        assertEquals(result.out, Files.readString(log, StandardCharsets.UTF_8));
        assertTrue(Files.exists(tempDir.resolve("match.suc")), "一致时写 .suc");
        assertFalse(Files.exists(tempDir.resolve("match.dif")), "一致时不写 .dif");
        List<String> report = Files.readString(tempDir.resolve("match.rpt")).lines().toList();
        assertEquals("match.sql\t" + reference + "\tOK\t2\t2\t2\t0\t-", report.get(1));
    }

    @Test
    @DisplayName("--logfile 与 --reference 不一致：退出 1，日志照旧写全，.dif/.rpt 产出")
    void logFileStillWrittenWhenTheReferenceDiffers() throws Exception {
        Path script = script("diff.sql", "_echo t\nalpha\nbeta\necho off\n");
        Path log = tempDir.resolve("actual2.out");
        Path reference = tempDir.resolve("diff.ref");
        Files.writeString(reference, "alpha\ngamma\n", StandardCharsets.UTF_8);

        Result result = run("--execute", script.toString(),
                "--logfile", log.toString(), "--reference", reference.toString());

        assertEquals(1, result.exitCode, "golden 不一致 ⇒ 退出 1");
        assertEquals("alpha\nbeta\n", result.out);
        assertEquals(result.out, Files.readString(log, StandardCharsets.UTF_8));
        assertFalse(Files.exists(tempDir.resolve("diff.suc")), "不一致时不写 .suc");
        assertEquals("      1 alpha\r\n-     2 beta\r\n+     2 gamma\r\n",
                Files.readString(tempDir.resolve("diff.dif"), StandardCharsets.UTF_8));
        assertTrue(Files.readString(tempDir.resolve("diff.rpt")).contains("\tDIFF\t"));
    }

    @Test
    @DisplayName("--logfile 的目录不存在：stderr 报可读错误 + 退出 1，stdout 为空（脚本不跑）")
    void missingLogDirectoryIsReported() throws Exception {
        Path script = script("x.sql", "_assert 1 = 1;\n");

        Result result = run("--execute", script.toString(),
                "--logfile", tempDir.resolve("no-such-dir/run.out").toString());

        assertEquals(1, result.exitCode);
        assertEquals("", result.out);
        assertTrue(result.err.contains("Cannot write the log file ["), result.err);
    }

    @Test
    @DisplayName("交互式形态：--logfile 记录**当前会话**的操作结果（会话里的每一行都写进去）")
    void logFileRecordsTheConsoleSession() throws Exception {
        Path log = tempDir.resolve("console.out");

        Result result = run(new ScriptedLineSource(List.of("_echo t", "from-console", "echo off",
                        "_assert 1 = 1;")),
                "--logfile", log.toString());

        assertEquals(0, result.exitCode, "stderr: " + result.err);
        String written = Files.readString(log, StandardCharsets.UTF_8);
        // 控制台日志是"所见即所得"的转录：横幅、提示符、敲进去的行、输出，逐行都在
        assertEquals("dbcli (SlackerDB command line client)\n"
                        + "dbcli> _echo t\n"
                        + "   > from-console\n"
                        + "   > echo off\n"
                        + "from-console\n"
                        + "dbcli> _assert 1 = 1;\n"
                        + "Assert successful.\n",
                written, "控制台日志必须与屏幕逐行一致");
    }

    @Test
    @DisplayName("脚本失败（退出 1）时 --logfile 照旧写全=回显语句 + 数据输出")
    void logFileIsWrittenEvenWhenTheScriptFails() throws Exception {
        Path script = script("fail.sql", "_echo t\nbefore-failure\necho off\n_assert 1 = 2, bad\n");
        Path log = tempDir.resolve("failed.out");

        Result result = run("--execute", script.toString(), "--logfile", log.toString());

        assertEquals(1, result.exitCode);
        assertEquals("before-failure\n_assert 1 = 2, bad\nAssert [bad] fail.\n",
                Files.readString(log, StandardCharsets.UTF_8),
                "失败也要把回显与数据输出写全（它就是这次运行的日志）");
        assertEquals("before-failure\nAssert [bad] fail.\n", result.out, "stdout 里没有回显");
        assertTrue(Files.readString(log).contains("before-failure"), Files.readString(log));
    }

    @Test
    @DisplayName("--logfile 的相对路径按**进程当前目录**解析（脚本里的路径才跟脚本所在目录）")
    void relativeLogFileIsResolvedAgainstTheProcessDirectory() throws Exception {
        Path script = script("relative.sql", "_echo t\nrelative-log\necho off\n");
        Path processDir = Path.of("").toAbsolutePath();
        Path written = processDir.resolve("dbcli-relative-log-test.out");

        try {
            Result result = run("--execute", script.toString(), "--logfile", written.getFileName().toString());

            assertEquals(0, result.exitCode, "stderr: " + result.err);
            assertTrue(Files.exists(written), "相对 --logfile 应落在进程当前目录: " + written);
            assertEquals(result.out, Files.readString(written, StandardCharsets.UTF_8));
        } finally {
            Files.deleteIfExists(written);
        }
    }

    @Test
    @DisplayName("帮助里宣传了 --logfile/--reference/--profile，且不再有 --logfile-timing")
    void helpListsNewOptions() {
        Result result = run("--help");

        assertEquals(0, result.exitCode);
        for (String option : new String[] {"--logfile", "--reference", "--profile"}) {
            assertTrue(result.out.contains(option), "帮助里应有 " + option + ": " + result.out);
        }
        assertFalse(result.out.contains("--logfile-timing"),
                "--logfile-timing 已删除，帮助里不得再出现: " + result.out);
        assertFalse(result.out.contains("TSV"), "语句级 TSV 日志已删除: " + result.out);
        assertFalse(result.out.contains("not implemented yet"),
                "控制台已实现，帮助里不得再写未实现: " + result.out);
    }
}
