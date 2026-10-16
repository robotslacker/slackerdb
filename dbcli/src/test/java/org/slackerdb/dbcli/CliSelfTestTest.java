package org.slackerdb.dbcli;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

import java.io.ByteArrayInputStream;
import java.io.PrintWriter;
import java.io.StringWriter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code --selftest} 的命令行级测试。
 *
 * <p>验收口径是"逐项打印 {@code PASS}/{@code FAIL}，有 FAIL 时退出码非 0"。这里只做接线与
 * 结果口径的验证（自检项自身的正确性由它们检查的那些契约测试保证）：</p>
 * <ul>
 *   <li>默认跑法必须是 hermetic 的（不连数据库、不读 stdin、不需要脚本）；</li>
 *   <li>全部 PASS → 退出 0，且输出里没有 FAIL；</li>
 *   <li>覆盖到任务书点名的几类：分析器/IR、表格渲染、断言、比对、退出码。</li>
 * </ul>
 */
class CliSelfTestTest {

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
    @DisplayName("--selftest 全绿：逐项 PASS、退出码 0、没有 FAIL")
    void selfTestIsGreen() {
        Result result = run("--selftest");

        assertEquals(0, result.exitCode, "自检失败时输出:\n" + result.out + result.err);
        assertFalse(result.out.contains("FAIL"), result.out);
        assertTrue(result.out.contains("PASS analyzer:"), result.out);
        assertTrue(result.out.contains("PASS splitter:"), result.out);
        assertTrue(result.out.contains("PASS renderer:"), result.out);
        assertTrue(result.out.contains("PASS assert:"), result.out);
        assertTrue(result.out.contains("PASS compare:"), result.out);
        assertTrue(result.out.contains("PASS exit code:"), result.out);
        assertTrue(result.out.contains("PASS logfile:"), result.out);
        assertTrue(result.out.contains("Self test successful ("), result.out
                + " <- 最后应有汇总行");
        assertEquals("", result.err, "自检默认不产生 stderr 输出");
    }

    @Test
    @DisplayName("--selftest 默认 hermetic：不出现数据库检查项")
    void selfTestIsHermeticByDefault() {
        Result result = run("--selftest");

        assertFalse(result.out.contains("PASS database:"), result.out);
        assertFalse(result.out.contains("database"), result.out);
    }

    @Test
    @DisplayName("--selftest 优先于其它动作：给了 --execute 也只跑自检")
    void selfTestWinsOverExecute() {
        Result result = run("--selftest", "--execute", "no-such-script.sql");

        assertEquals(0, result.exitCode);
        assertTrue(result.out.contains("Self test successful ("), result.out);
        assertEquals("", result.err);
    }
}
