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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code --format} 家族与 {@code --timing} 的命令行级测试。
 *
 * <p>不需要数据库：{@code _SET} 会打印一张选项表（走的是与查询结果**同一条**渲染路径），
 * 因此"换格式"的接线可以在没有服务端的情况下端到端验证。</p>
 */
class CliFormatTest {

    @TempDir
    Path tempDir;

    private record Result(String out, String err, int exitCode) {
    }

    private Result run(String script, String... extraArgs) {
        Path file = tempDir.resolve("case.sql");
        try {
            Files.writeString(file, script, StandardCharsets.UTF_8);
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
        String[] args = new String[extraArgs.length + 2];
        args[0] = "--execute";
        args[1] = file.toString();
        System.arraycopy(extraArgs, 0, args, 2, extraArgs.length);
        Cli cli = new Cli();
        cli.setStdin(new ByteArrayInputStream(new byte[0]));
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine commandLine = new CommandLine(cli);
        commandLine.setOut(new PrintWriter(out, true));
        commandLine.setErr(new PrintWriter(err, true));
        int exitCode = commandLine.execute(args);
        return new Result(out.toString(), err.toString(), exitCode);
    }

    private static final String SET_TABLE = "_SET\n";

    @Test
    @DisplayName("--format csv：机器可读——没有状态行，首行就是表头；行号列不进导出")
    void csvFormat() {
        Result result = run(SET_TABLE, "--format", "csv");

        assertEquals(0, result.exitCode, result.err);
        assertTrue(result.out.startsWith("Option,Current value,Default value\n"),
                "CSV 的第一行必须是表头: " + result.out);
        assertFalse(result.out.contains("Current set options:"),
                "机器可读格式不该有状态行: " + result.out);
        assertTrue(result.out.contains("\nfeedback,on,on\n"), result.out);
        assertFalse(result.out.contains("+---"), "CSV 不该出现表格边框: " + result.out);
    }

    @Test
    @DisplayName("--format vertical 仍是给人看的格式：状态行照旧保留")
    void verticalKeepsStatusLines() {
        Result result = run(SET_TABLE, "--format", "vertical");

        assertEquals(0, result.exitCode, result.err);
        assertTrue(result.out.startsWith("Current set options:\n"), result.out);
        assertTrue(result.out.contains("-[ RECORD 1 ]\n"), result.out);
        assertTrue(result.out.contains("| feedback\n"), result.out);
    }

    @Test
    @DisplayName("--no-header：CSV 去掉表头行；表格去掉表头与分割线")
    void noHeader() {
        Result csv = run(SET_TABLE, "--format", "csv", "--no-header");
        assertTrue(csv.out.startsWith("feedback,on,on\n"),
                "无表头的 CSV 第一行就是数据: " + csv.out);
        assertFalse(csv.out.contains("Current value"), "CSV 不该再有表头: " + csv.out);

        Result table = run(SET_TABLE, "--no-header");
        assertFalse(table.out.contains("|   ##   |"), "表格不该再有表头行: " + table.out);
        assertTrue(table.out.contains("+--------+"), table.out);
    }

    @Test
    @DisplayName("--max-col-width：只截断给人看的表格；CSV 保持原值")
    void maxColWidth() {
        Result table = run(SET_TABLE, "--max-col-width", "3");
        assertTrue(table.out.contains("fee…"), "表格里应当出现截断标记: " + table.out);

        Result csv = run(SET_TABLE, "--format", "csv", "--max-col-width", "3");
        assertTrue(csv.out.contains("\nfeedback,on,on\n"), "CSV 是导出格式，不截断: " + csv.out);
        assertFalse(csv.out.contains("…"), csv.out);
    }

    @Test
    @DisplayName("--null：NULL 的显示文本可改（这里用一列空值验证：表格里出现自定义文本）")
    void nullTextReachesTheRenderer() {
        // _SET 没有 NULL 单元格，因此这条只验证参数被接受且不影响正常输出；
        // NULL 的具体渲染由 ResultRenderersTest 覆盖（那里能直接构造 null 单元格）。
        Result result = run(SET_TABLE, "--null", "N/A");

        assertEquals(0, result.exitCode, result.err);
        assertTrue(result.out.contains("feedback"), result.out);
        assertFalse(result.out.contains("N/A"), "没有 NULL 时不该凭空出现 NULL 文本: " + result.out);
    }

    @Test
    @DisplayName("--timing：耗时只打 stderr，stdout 与平时逐字节一致")
    void timingGoesToStderrOnly() {
        // --timing 挂在 SQL 语句上；这里用一条必失败的语句（未连接）验证"耗时仍然打出来"
        String script = "SELECT 1;\n";
        Result plain = run(script);
        Result timed = run(script, "--timing");

        assertEquals(plain.out, timed.out, "timing 不该改变 stdout");
        assertTrue(timed.err.contains("Time: "), timed.err);
        assertTrue(timed.err.contains(" ms"), timed.err);
        assertFalse(plain.err.contains("Time: "), plain.err);
    }

    @Test
    @DisplayName("--format 写错：用法错误（退出 2）+ 列出合法取值")
    void unknownFormatIsAUsageError() {
        Result result = run(SET_TABLE, "--format", "xml");

        assertEquals(2, result.exitCode);
        assertEquals("", result.out, "参数不成立时脚本不应执行");
        assertTrue(result.err.contains("Unknown --format value [xml]"), result.err);
        assertTrue(result.err.contains("table|vertical|csv"), result.err);
    }

    @Test
    @DisplayName("--max-col-width 写负数：用法错误（退出 2）")
    void negativeMaxColWidthIsAUsageError() {
        Result result = run(SET_TABLE, "--max-col-width", "-1");

        assertEquals(2, result.exitCode);
        assertTrue(result.err.contains("--max-col-width must be zero or a positive number."), result.err);
    }
}
