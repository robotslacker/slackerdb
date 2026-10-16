package org.slackerdb.dbcli;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

import java.io.PrintWriter;
import java.io.StringWriter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 命令行入口冒烟测试。
 *
 * <p>验证四件在后续所有步骤里都必须成立的事：</p>
 * <ol>
 *   <li>{@code --version} 能打印出 Maven 过滤进来的版本号（证明资源过滤链路有效）；</li>
 *   <li>{@code --help} 可用（证明 picocli 命令树接线正确）；</li>
 *   <li><b>不带参数时打印用法帮助</b>（而不是任何占位/调试文案），退出码 0；</li>
 *   <li><b>流分离纪律</b>：解析错误只写 stderr，stdout 保持为空 —— 这是"stdout 只放数据、
 *       因为它要被 _COMPARE 与 golden 夹具逐字节比对"这条硬约束的最早一道防线（见 docs/dbcli-design.md §3.7）。</li>
 * </ol>
 */
class CliSmokeTest {

    private CommandLine newCommandLine(StringWriter out, StringWriter err) {
        CommandLine commandLine = new CommandLine(new Cli());
        commandLine.setOut(new PrintWriter(out, true));
        commandLine.setErr(new PrintWriter(err, true));
        return commandLine;
    }

    @Test
    @DisplayName("--version 打印版本号（来自 Maven 资源过滤）")
    void versionIsPrinted() {
        StringWriter out = new StringWriter();
        int exitCode = newCommandLine(out, new StringWriter()).execute("--version");

        assertEquals(0, exitCode, "打印版本应当成功退出");
        String printed = out.toString();
        assertTrue(printed.contains("dbcli"), "版本行应包含程序名，实际输出: " + printed);
        assertTrue(printed.contains("0.2.1"), "版本号必须来自 project.version，实际输出: " + printed);
    }

    @Test
    @DisplayName("--help 可用")
    void helpIsAvailable() {
        StringWriter out = new StringWriter();
        int exitCode = newCommandLine(out, new StringWriter()).execute("--help");

        assertEquals(0, exitCode, "帮助应当成功退出");
        String printed = out.toString();
        assertTrue(printed.contains("dbcli"), "帮助里应有命令名，实际输出: " + printed);
        assertTrue(printed.contains("--nologo"), "帮助里应列出 --nologo，实际输出: " + printed);
    }

    @Test
    @DisplayName("不带参数时打印用法帮助，且退出码为 0（不打印任何占位文案）")
    void noArgumentsPrintsUsage() {
        StringWriter out = new StringWriter();
        int exitCode = newCommandLine(out, new StringWriter()).execute();

        assertEquals(0, exitCode, "打印帮助应当成功退出");
        String printed = out.toString();
        assertTrue(printed.contains("Usage: dbcli"), "应当打印用法帮助，实际输出: " + printed);
        assertTrue(printed.contains("--help"), "帮助里应列出 --help，实际输出: " + printed);
        assertTrue(printed.contains("Documentation:"), "帮助里应给出文档指引，实际输出: " + printed);
        // 回归护栏：开发期的占位文案不得再出现在产物里
        assertTrue(!printed.contains("M0 step"), "不得打印开发占位文案，实际输出: " + printed);
        assertTrue(!printed.contains("skeleton is alive"), "不得打印开发占位文案，实际输出: " + printed);
    }

    @Test
    @DisplayName("只给 --nologo（无其它动作）时也打印帮助，退出码 0")
    void nologoOnlyStillPrintsUsage() {
        StringWriter out = new StringWriter();
        int exitCode = newCommandLine(out, new StringWriter()).execute("--nologo");

        assertEquals(0, exitCode);
        assertTrue(out.toString().contains("Usage: dbcli"), "实际输出: " + out);
    }

    @Test
    @DisplayName("解析错误：退出码非 0，且错误只进 stderr（stdout 必须为空）")
    void parseErrorGoesToStderrOnly() {
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        int exitCode = newCommandLine(out, err).execute("--no-such-option");

        assertNotEquals(0, exitCode, "未知选项应当以非 0 退出");
        assertEquals("", out.toString(), "解析错误时 stdout 必须为空，实际输出: " + out);
        assertTrue(err.toString().contains("Unknown option"),
                "错误信息应出现在 stderr，实际输出: " + err);
    }
}
