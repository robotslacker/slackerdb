package org.slackerdb.dbcli;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

import java.io.PrintWriter;
import java.io.StringWriter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 命令行入口冒烟测试。
 *
 * <p>验证这些在后续所有步骤里都必须成立的事：</p>
 * <ol>
 *   <li>{@code --version} 打印**构建期生成**的细粒度版本 + {@code Build Time} 两行，
 *       形态镜像服务端的 {@code [SERVER] VERSION: …}（这里是 {@code [CLIENT] VERSION: …}）
 *       （证明"版本来自构建"这条链路有效，且没有漏出未替换的 {@code ${...}} 占位符）；</li>
 *   <li>{@code --help} 可用，且**不含**版本与构建时间（{@code --version} 是版本信息的唯一入口）；</li>
 *   <li><b>不带参数时打印用法帮助</b>（而不是任何占位/调试文案），退出码 0；</li>
 *   <li><b>流分离纪律</b>：解析错误只写 stderr，stdout 保持为空 —— 这是"stdout 只放数据、
 *       因为它要被 _COMPARE 与 golden 夹具逐字节比对"这条硬约束的最早一道防线。</li>
 * </ol>
 */
class CliSmokeTest {

    /**
     * 细粒度版本的形状：{@code <project.version>+<yyyyMMdd.HHmmss>}。
     *
     * <p>这里刻意不写死 {@code 0.2.1}：版本串由构建期生成，构建时刻每次构建都不同，
     * 断言写死会让测试在"同一天第二次构建"时变脆（那是测试的问题，不是产品的）。
     * <b>不含 git 信息</b>：版本串里不再有 {@code -<提交>} 与 {@code -dirty}。</p>
     */
    private static final String FINE_GRAINED_VERSION =
            "\\d+\\.\\d+\\.\\d+\\+\\d{8}\\.\\d{6}";

    /** {@code --help} 里不得出现的 project version 现象（用"加号后跟时间戳"的形状判断，不误伤大小/端口这类数字）。 */
    private static final String BUILD_STAMP_SHAPE = "\\+\\d{8}\\.\\d{6}";

    private CommandLine newCommandLine(StringWriter out, StringWriter err) {
        CommandLine commandLine = new CommandLine(new Cli());
        commandLine.setOut(new PrintWriter(out, true));
        commandLine.setErr(new PrintWriter(err, true));
        return commandLine;
    }

    @Test
    @DisplayName("--version 打印 [CLIENT] VERSION/Build Time 两行（来自构建期生成，不含未替换占位符）")
    void versionPrintsFineGrainedVersionAndBuildTime() {
        StringWriter out = new StringWriter();
        int exitCode = newCommandLine(out, new StringWriter()).execute("--version");

        assertEquals(0, exitCode, "打印版本应当成功退出");
        String printed = out.toString();
        String[] lines = printed.split("\\R");
        assertEquals(2, lines.length, "版本输出正好两行（VERSION 行 + Build Time 行）:\n" + printed);
        // 两行都带 [CLIENT] 前缀，日志里一眼看出是谁打印的；客户端名字不在这里
        // （横幅与 --help 抬头已经带着它）
        assertTrue(lines[0].startsWith("[CLIENT] VERSION: "),
                "第一行应是 [CLIENT] VERSION: + 细粒度版本:\n" + printed);
        assertTrue(lines[0].trim().matches("\\[CLIENT\\] VERSION: " + FINE_GRAINED_VERSION),
                "第一行版本串必须是细粒度版本 "
                        + "<project.version>+<yyyyMMdd.HHmmss>（不含 git 信息），实际:\n" + printed);
        // 版本串里不再有 git 信息：既没有 -dirty，也没有 -<短提交>
        assertFalse(lines[0].contains("-dirty"), "版本串不该再有 -dirty:\n" + printed);
        assertFalse(lines[0].matches(".*\\+\\d{8}\\.\\d{6}-.*"),
                "版本串不该再追加 -<git 短提交>:\n" + printed);
        assertTrue(lines[1].matches("\\[CLIENT\\] Build Time: \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"),
                "第二行应是 [CLIENT] Build Time: + 本地构建时间:\n" + printed);
        assertFalse(printed.contains("dbcli (SlackerDB command line client)"),
                "--version 里不该再出现客户端名字（名字归横幅与 --help 抬头）:\n" + printed);
        // 生成物读不到时的降级值也必须可读，绝不能漏出 Maven 占位符
        assertFalse(printed.contains("${"), "版本输出不得漏出未替换的占位符:\n" + printed);
        assertFalse(printed.contains("project.version"), printed);
    }

    @Test
    @DisplayName("--help 可用，且不含版本串/Build Time（--version 是版本信息的唯一入口）")
    void helpIsAvailableWithoutVersionInformation() {
        StringWriter out = new StringWriter();
        int exitCode = newCommandLine(out, new StringWriter()).execute("--help");

        assertEquals(0, exitCode, "帮助应当成功退出");
        String printed = out.toString();
        assertTrue(printed.contains("dbcli (SlackerDB command line client)"),
                "帮助抬头应只有客户端名字，实际输出: " + printed);
        assertTrue(printed.contains("--nologo"), "帮助里应列出 --nologo，实际输出: " + printed);
        assertFalse(printed.contains("Build Time"),
                "帮助里不该出现 Build Time（只有 --version 打印它），实际输出: " + printed);
        assertFalse(printed.matches("(?s).*" + BUILD_STAMP_SHAPE + ".*"),
                "帮助里不该出现细粒度版本串，实际输出: " + printed);
        assertFalse(printed.contains("${project.version}"),
                "帮助里不得漏出未替换的 Maven 占位符: " + printed);
        assertFalse(printed.contains("${maven.build.timestamp}"),
                "帮助里不得漏出未替换的 Maven 占位符: " + printed);
        assertFalse(printed.contains("--selftest"),
                "自检机制已删除，帮助里不得再宣传 --selftest: " + printed);
        // 已删除的选项/子命令不得再出现在帮助里
        assertFalse(printed.contains("--interactive"),
                "--interactive 已删除，帮助里不得再出现: " + printed);
        assertFalse(printed.contains("--logfile-timing"),
                "--logfile-timing 已删除，帮助里不得再出现: " + printed);
        for (String removed : new String[] {"start|stop|status", "Subcommand", "start --execute"}) {
            assertFalse(printed.contains(removed),
                    "子命令已删除，帮助里不得再出现 [" + removed + "]: " + printed);
        }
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
        assertFalse(printed.contains("M0 step"), "不得打印开发占位文案，实际输出: " + printed);
        assertFalse(printed.contains("skeleton is alive"), "不得打印开发占位文案，实际输出: " + printed);
        assertFalse(printed.contains("${project.version}"), "不得漏出未替换的占位符，实际输出: " + printed);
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

    @Test
    @DisplayName("--selftest 已删除：按未知选项拒绝（stderr 报错、退出码非 0、stdout 为空）")
    void selfTestOptionIsGone() {
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        int exitCode = newCommandLine(out, err).execute("--selftest");

        assertNotEquals(0, exitCode, "已删除的选项必须以非 0 退出");
        assertEquals("", out.toString(), "解析错误时 stdout 必须为空，实际输出: " + out);
        assertTrue(err.toString().contains("Unknown option"),
                "应当由 picocli 报未知选项，实际输出: " + err);
        assertTrue(err.toString().contains("'--selftest'"),
                "错误里应点到 --selftest，实际输出: " + err);
    }
}
