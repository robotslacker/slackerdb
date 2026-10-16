package org.slackerdb.dbcli.repl;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.dbcli.engine.ScriptContext;
import org.slackerdb.dbcli.engine.ScriptOutput;
import org.slackerdb.dbcli.engine.ScriptRunner;
import org.slackerdb.dbcli.engine.VariableResolver;
import org.slackerdb.dbcli.sql.JdbcSqlExecutor;
import org.slackerdb.dbcli.sql.SqlExecutor;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 交互式控制台的 hermetic 测试（**不需要 TTY，也不需要数据库**）。
 *
 * <p>脚本只用不需要数据库的命令（{@code _ECHO}/{@code _ASSERT}/{@code _SET}/{@code _EXIT}），
 * 因此这里验证的是控制台本身的行为：提示符与续行提示、EOF/Ctrl-C/Ctrl-D 的处理、
 * {@code _EXIT} 的退出码、横幅只走 stderr（stdout 只放数据）。</p>
 *
 * <p>"控制台与批处理产出相同 stdout / {@code --logfile}"这条验收标准在
 * {@code CliConsoleModeTest} 里从命令行一侧验证（那里两种跑法用同一套参数）。</p>
 */
class InteractiveConsoleTest {

    @TempDir
    Path tempDir;

    private final StringWriter out = new StringWriter();
    private final StringWriter err = new StringWriter();
    private SqlExecutor executor;
    private ScriptContext context;
    private ScriptRunner runner;

    @BeforeEach
    void setUp() {
        executor = new JdbcSqlExecutor();
        context = new ScriptContext(executor, new ScriptOutput(new PrintWriter(out, true),
                new PrintWriter(err, true)), new VariableResolver(Map.of()), tempDir);
        runner = new ScriptRunner(context);
    }

    @AfterEach
    void tearDown() {
        context.close();
    }

    private int run(ScriptedLineSource lines, boolean noLogo) {
        return new InteractiveConsole(runner, context, lines, new PrintWriter(err, true), noLogo).run();
    }

    @Test
    @DisplayName("多行语句：语句没写完时用续行提示符，写完后回到主提示符")
    void continuationPromptWhileAStatementIsIncomplete() {
        ScriptedLineSource lines = new ScriptedLineSource(List.of("_echo title", "hello", "echo off"));

        int code = run(lines, true);

        assertEquals(0, code);
        assertTrue(out.toString().contains("hello"), out.toString());
        List<String> prompts = lines.prompts();
        assertEquals(InteractiveConsole.PROMPT, prompts.get(0));
        assertEquals(InteractiveConsole.CONTINUATION_PROMPT, prompts.get(1), prompts.toString());
        assertEquals(InteractiveConsole.CONTINUATION_PROMPT, prompts.get(2), prompts.toString());
        // 最后多读一次才拿到 EOF，此时缓冲已清空 → 又是主提示符
        assertEquals(InteractiveConsole.PROMPT, prompts.get(3), prompts.toString());
    }

    @Test
    @DisplayName("横幅走 stderr：--nologo 时不打印，stdout 始终只有数据")
    void bannerGoesToStderrOnly() {
        run(new ScriptedLineSource(List.of("_echo t", "data", "echo off")), false);

        assertTrue(err.toString().contains("Interactive console."), err.toString());
        assertEquals("data\n", out.toString(), "stdout 只能有数据");

        StringWriter quietErr = new StringWriter();
        StringWriter quietOut = new StringWriter();
        try (SqlExecutor quietExecutor = new JdbcSqlExecutor();
             ScriptContext quietContext = new ScriptContext(quietExecutor,
                     new ScriptOutput(new PrintWriter(quietOut, true), new PrintWriter(quietErr, true)),
                     new VariableResolver(Map.of()), tempDir)) {
            new InteractiveConsole(new ScriptRunner(quietContext),
                    quietContext, new ScriptedLineSource(List.of()), new PrintWriter(quietErr, true), true).run();
        }
        assertEquals("", quietErr.toString(), "--nologo 不应打印横幅");
        assertEquals("", quietOut.toString());
    }

    @Test
    @DisplayName("EOF（Ctrl-D）：收尾退出，没写完的语句如实报错并以 1 退出")
    void eofFinishesAndReportsIncompleteStatement() {
        ScriptedLineSource lines = new ScriptedLineSource(List.of("select 1"));

        int code = run(lines, true);

        assertEquals(1, code);
        assertTrue(err.toString().contains("Incomplete statement at the end of script [<console>]"),
                err.toString());
    }

    @Test
    @DisplayName("Ctrl-C：丢掉没写完的缓冲，后面的输入从头开始（不是退出控制台）")
    void interruptDiscardsThePendingStatement() {
        // 第二次 readLine 抛中断：此时缓冲里是 "_echo title"
        ScriptedLineSource lines = new ScriptedLineSource(
                List.of("_echo title", "_echo t", "hello", "echo off"), Set.of(1));

        int code = run(lines, true);

        assertEquals(0, code);
        assertTrue(out.toString().contains("hello"), out.toString());
        assertFalse(out.toString().contains("title"), "被取消的输入不得出现在输出里: " + out);
        assertTrue(lines.prompts().get(2).equals(InteractiveConsole.PROMPT),
                "中断之后应当回到主提示符: " + lines.prompts());
    }

    @Test
    @DisplayName("_EXIT n：控制台立刻收尾，退出码就是 n，后续输入不再执行")
    void exitStopsTheConsole() {
        ScriptedLineSource lines = new ScriptedLineSource(
                List.of("_assert 1 = 1;", "_exit 5", "_echo t", "never", "echo off"));

        int code = run(lines, true);

        assertEquals(5, code);
        assertTrue(out.toString().contains("Assert successful."), out.toString());
        assertFalse(out.toString().contains("never"), out.toString());
        assertEquals(2, lines.prompts().size(), "读到 _exit 之后不该再取行: " + lines.prompts());
    }

    @Test
    @DisplayName("一行多条语句：粘一行就逐条执行（与批处理同一段切分逻辑）")
    void severalStatementsOnOneLine() {
        ScriptedLineSource lines = new ScriptedLineSource(List.of("_assert 1 = 1; _assert 2 = 2;"));

        int code = run(lines, true);

        assertEquals(0, code);
        assertEquals(2, countOccurrences(out.toString(), "Assert successful."), out.toString());
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int index = text.indexOf(needle);
        while (index >= 0) {
            count++;
            index = text.indexOf(needle, index + needle.length());
        }
        return count;
    }
}
