package org.slackerdb.dbcli.engine;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 错误定位：脚本形态的错误必须带"哪个文件第几行"，{@code _START} 嵌套要露出完整的调用链。
 *
 * <p>这条能力是"千行级测试脚本可维护"的前提：没有位置前缀时，出现一条
 * {@code Not connected.} / {@code Unknown command [...]}，使用者只知道脚本里有错，不知道该改哪一行。</p>
 *
 * <p>三条纪律：</p>
 * <ol>
 *   <li>位置是**语句的第一行**，不是报错时读到的最后一行（多行语句必须报起始行）；</li>
 *   <li>{@code _START} 嵌套按外层到内层拼：{@code parent.sql:2 → child.sql:1: }；</li>
 *   <li><b>交互式控制台不带前缀</b>：人手敲的输入没有"文件行号"这回事（见 {@code ScriptContext.locationPrefix}）。</li>
 * </ol>
 */
class ErrorLocationTest {

    @TempDir
    Path tempDir;

    private StringWriter out;
    private StringWriter err;
    private FakeSqlExecutor sql;
    private ScriptContext context;

    @BeforeEach
    void setUp() {
        out = new StringWriter();
        err = new StringWriter();
        sql = new FakeSqlExecutor();
        sql.requireConnection();
        context = new ScriptContext(sql,
                new ScriptOutput(new PrintWriter(out, true), new PrintWriter(err, true)),
                new VariableResolver(Map.of()), tempDir);
    }

    @AfterEach
    void tearDown() {
        context.close();
    }

    private int runFile(String name, String content) throws IOException {
        Path file = tempDir.resolve(name);
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return new ScriptRunner(context).runFile(file, List.of());
    }

    private int runText(String name, String content) {
        return new ScriptRunner(context).runText(content, name, List.of());
    }

    @Test
    @DisplayName("文件脚本的错误带 '文件:行号: ' 前缀（注释行与空行不参与，但行号照数）")
    void fileErrorsCarryFileAndLine() throws IOException {
        // 第 1 行注释、第 2 行空行都是"跳过的行"，但它们在文件里确实占了一行：
        // 错误必须报第 3 行，而不是"第 1 条有效行"
        int code = runFile("loc.sql", "-- a comment\n\n_bogus xxx\n");

        assertEquals(1, code);
        assertTrue(err.toString().contains("loc.sql:3: Unknown command [_bogus]"),
                "实际 stderr: " + err);
    }

    @Test
    @DisplayName("多行语句报它的**起始行**，不是报错时已经读到的最后一行")
    void multilineStatementReportsItsFirstLine() throws IOException {
        int code = runFile("multi.sql", """
                _sleep 0
                select 1
                , 2;
                """);

        assertEquals(1, code);
        assertTrue(err.toString().contains("multi.sql:2: Not connected."), "实际 stderr: " + err);
    }

    @Test
    @DisplayName("一行多条语句：每条都算在这一行上")
    void severalStatementsOnOneLineShareTheLine() throws IOException {
        int code = runFile("one.sql", "_sleep 0\nselect 1; select 2;\n");

        assertEquals(1, code);
        assertTrue(err.toString().contains("one.sql:2: Not connected."), "实际 stderr: " + err);
    }

    @Test
    @DisplayName("_START 嵌套：位置是 'parent.sql:2 → child.sql:1: '（两侧都要看得见）")
    void nestedStartShowsTheWholeCallChain() throws IOException {
        Files.writeString(tempDir.resolve("child.sql"), "_bogus child\n", StandardCharsets.UTF_8);
        int code = runFile("parent.sql", "_sleep 0\n_start child.sql\n");

        assertEquals(1, code);
        assertTrue(err.toString().contains("parent.sql:2 → child.sql:1: Unknown command [_bogus]"),
                "实际 stderr: " + err);
    }

    @Test
    @DisplayName("文本脚本（stdin 一类）也带位置：'<名称>:行号: '")
    void textScriptsCarryLocationToo() {
        int code = runText("<stdin>", "_sleep 0\nselect 1;\n");

        assertEquals(1, code);
        assertTrue(err.toString().contains("<stdin>:2: Not connected."), "实际 stderr: " + err);
    }

    @Test
    @DisplayName("交互式控制台不带位置前缀（没有文件可指）")
    void consoleSessionHasNoLocationPrefix() {
        int code;
        try (ScriptSession session = new ScriptRunner(context).openSession("<console>", null, List.of(), false)) {
            session.feedLine("_bogus");
            session.finish();
            code = context.finalExitCode();
        }

        assertEquals(1, code);
        assertEquals("Unknown command [_bogus]. Run _HELP for the command list.\n", err.toString(),
                "控制台的错误不应出现位置前缀");
    }

    @Test
    @DisplayName("语句结束时的未完成命令同样带位置（EOF 报的是这条语句的起始行）")
    void incompleteCommandAtEndOfFileCarriesLocation() throws IOException {
        int code = runFile("eof.sql", "_sleep 0\n_echo no closing\n");

        assertEquals(1, code);
        assertTrue(err.toString().contains("eof.sql:2: Incomplete command [_echo]"),
                "实际 stderr: " + err);
    }
}
