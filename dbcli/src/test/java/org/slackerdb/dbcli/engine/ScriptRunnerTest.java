package org.slackerdb.dbcli.engine;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 执行引擎的 hermetic 测试（用 {@link FakeSqlExecutor}，**不需要数据库**）。
 *
 * <p>覆盖的都是"引擎行为"而不是 JDBC 行为：语句累积（多行 / {@code create procedure} 的行首 {@code /}）、
 * {@code _ASSERT} 通过与失败、{@code _WHENEVER ERROR CONTINUE|EXIT n}、{@code _SPOOL} 的 tee、
 * {@code _ECHO}、{@code _START} 的递归与 {@code ARGVn}、{@code _EXIT} 退出码、未知命令、
 * 以及"错误 → 退出码 1 / 显式退出码优先"这条 §3.7 的核心语义。</p>
 */
class ScriptRunnerTest {

    @TempDir
    Path tempDir;

    private Harness harness;

    @BeforeEach
    void setUp() {
        harness = new Harness(tempDir);
    }

    @AfterEach
    void tearDown() {
        harness.close();
    }

    // ------------------------------------------------------------------ 语句累积

    @Test
    @DisplayName("多行语句累积：以 ';' 结尾才执行，语句原文保留内部换行")
    void accumulatesMultiLineStatement() {
        String script = "create table t (\n  id int\n);\nselect id from t;\n";

        int code = harness.run(script);

        assertEquals(0, code);
        assertEquals(List.of("create table t (\n  id int\n)", "select id from t"),
                harness.sql.statements);
    }

    @Test
    @DisplayName("create procedure 用行首 '/' 收尾：'/' 不计入语句原文")
    void accumulatesProcedureUntilSlash() {
        String script = "create procedure p() begin\n  select 1;\nend;\n/\nselect 2;\n";

        int code = harness.run(script);

        assertEquals(0, code);
        assertEquals(2, harness.sql.statements.size());
        assertEquals("create procedure p() begin\n  select 1;\nend;", harness.sql.statements.get(0));
        assertEquals("select 2", harness.sql.statements.get(1));
    }

    @Test
    @DisplayName("注释行与空行被跳过，语句内部的行原样保留")
    void skipsCommentAndBlankLines() {
        String script = "-- a comment\n\n# another comment\nselect 1;\n";

        int code = harness.run(script);

        assertEquals(0, code);
        assertEquals(List.of("select 1"), harness.sql.statements);
    }

    // -------------------------------------------------------------- 一行多条语句

    @Test
    @DisplayName("一行两条语句：按顶层 ';' 逐条执行")
    void twoStatementsOnOneLine() {
        int code = harness.run("select 1; select 2;\n");

        assertEquals(0, code);
        assertEquals(List.of("select 1", "select 2"), harness.sql.statements);
    }

    @Test
    @DisplayName("一行三条语句：逐条执行，顺序不变")
    void threeStatementsOnOneLine() {
        int code = harness.run("select 1; select 2; select 3;\n");

        assertEquals(0, code);
        assertEquals(List.of("select 1", "select 2", "select 3"), harness.sql.statements);
    }

    @Test
    @DisplayName("语句后面的行注释不进缓冲：'select 1; -- 注释' 之后缓冲为空（不会误报未写完）")
    void trailingCommentDoesNotKeepTheBuffer() {
        int code = harness.run("select 1; -- a comment; still a comment\n_assert 1 = 1;\n");

        assertEquals(0, code);
        assertEquals(List.of("select 1"), harness.sql.statements);
        assertTrue(harness.stdout().contains("Assert successful."), harness.stdout());
        assertEquals("", harness.stderr(), "不应有 Incomplete statement: " + harness.stderr());
    }

    @Test
    @DisplayName("引号里的 ';' 不是分隔符：'insert into t values (''a;b'')' 是一条语句")
    void semicolonInsideQuotesIsNotASeparator() {
        int code = harness.run("insert into t values ('a;b');\n");

        assertEquals(0, code);
        assertEquals(1, harness.sql.statements.size(), harness.sql.statements.toString());
        assertTrue(harness.sql.statements.get(0).contains("a;b"), harness.sql.statements.get(0));
    }

    @Test
    @DisplayName("{% %} 断言里的 ';' 不是分隔符")
    void semicolonInsideAssertBracesIsNotASeparator() {
        int code = harness.run("_assert {% ';' = ';' %};\n");

        assertEquals(0, code);
        assertTrue(harness.stdout().contains("Assert successful."), harness.stdout());
    }

    @Test
    @DisplayName("'/' 收尾的块与一行多语句共存：procedure 内部的 ';' 不会被切坏")
    void slashTerminatedBlockSurvivesSplitting() {
        int code = harness.run("select 1;\n"
                + "create procedure p() begin\n"
                + "  select 2;\n"
                + "end;\n"
                + "/\n"
                + "select 3;\n");

        assertEquals(0, code);
        assertEquals(List.of("select 1", "create procedure p() begin\n  select 2;\nend;", "select 3"),
                harness.sql.statements);
    }

    @Test
    @DisplayName("末尾不完整的一段留在缓冲里继续累积，写完才执行")
    void incompleteTailKeepsAccumulating() {
        int code = harness.run("select 1; select 2\nfrom t;\n");

        assertEquals(0, code);
        assertEquals(List.of("select 1", "select 2\nfrom t"), harness.sql.statements);
    }

    @Test
    @DisplayName("多语句行里出现 _EXIT：同一行剩下的语句不再执行")
    void exitInTheMiddleOfALineStopsTheRest() {
        int code = harness.run("select 1; _exit 6; select 2;\n");

        assertEquals(6, code);
        assertEquals(List.of("select 1"), harness.sql.statements);
    }

    @Test
    @DisplayName("多语句行里的语法错误只影响那一条，后面的语句照跑")
    void syntaxErrorInOneStatementDoesNotAffectTheNext() {
        // `_assert` 形态非法 → 该条计一次错误；后面的 select 仍然执行
        int code = harness.run("_assert RESULT.NOSUCH = 1; select 2;\n");

        assertEquals(1, code);
        assertEquals(List.of("select 2"), harness.sql.statements);
        assertTrue(harness.stdout().contains("Assert fail. SyntaxError =>"), harness.stdout());
    }

    @Test
    @DisplayName("脚本结束时语句仍未写完：报 Incomplete statement 并以 1 退出（不静默丢掉）")
    void reportsIncompleteStatementAtEndOfScript() {
        int code = harness.run("select 1\n");

        assertEquals(1, code);
        assertTrue(harness.stderr().contains("Incomplete statement at the end of script"),
                "实际 stderr: " + harness.stderr());
        assertTrue(harness.sql.statements.isEmpty(), "没写完的语句不得被执行");
    }

    @Test
    @DisplayName("未知命令：给可读错误并计一次错误")
    void reportsUnknownCommand() {
        int code = harness.run("_NOTACOMMAND x\n");

        assertEquals(1, code);
        assertTrue(harness.stderr().contains("Unknown command [_NOTACOMMAND]"),
                "实际 stderr: " + harness.stderr());
    }

    // -------------------------------------------------------------------- SQL 输出

    @Test
    @DisplayName("查询：表 + 状态行进 stdout；_SET FEEDBACK OFF 只去掉状态行")
    void printsTableAndStatusLine() {
        harness.sql.setDefaultResult(FakeSqlExecutor.query(List.of("id"), List.of("INTEGER"),
                List.of(List.of(1), List.of(2)), "2 rows selected."));

        assertEquals(0, harness.run("select id from t;\n"));
        assertTrue(harness.stdout().contains("2 rows selected."), "实际 stdout: " + harness.stdout());
        assertTrue(harness.stdout().contains("| id |"), "实际 stdout: " + harness.stdout());

        Harness other = new Harness(tempDir);
        try {
            other.sql.setDefaultResult(FakeSqlExecutor.query(List.of("id"), List.of("INTEGER"),
                    List.of(List.of(1)), "1 row selected."));
            assertEquals(0, other.run("_set FEEDBACK OFF\nselect id from t;\n"));
            assertTrue(other.stdout().contains("| id |"), "表格仍要打印: " + other.stdout());
            assertFalse(other.stdout().contains("row selected."), "状态行应被关掉: " + other.stdout());
        } finally {
            other.close();
        }
    }

    @Test
    @DisplayName("SQL 错误：错误原文进 stderr、脚本以 1 退出、上一条模型仍可被断言观察")
    void reportsSqlError() {
        harness.sql.setError("select broken", "ERROR: boom");

        int code = harness.run("select broken;\n_assert RESULT.ERRORCODE = 1;\n");

        assertEquals(1, code);
        assertTrue(harness.stderr().contains("ERROR: boom"), "实际 stderr: " + harness.stderr());
        assertTrue(harness.stdout().contains("Assert successful."), "实际 stdout: " + harness.stdout());
    }

    // --------------------------------------------------------------------- ASSERT

    @Test
    @DisplayName("_ASSERT 通过：状态文案进 stdout，退出码 0")
    void assertPasses() {
        harness.sql.setDefaultResult(FakeSqlExecutor.query(List.of("id", "name"),
                List.of("INTEGER", "VARCHAR"), List.of(List.of(1, "alpha")), "1 row selected."));

        int code = harness.run("select id, name from t;\n"
                + "_assert RESULT.ROWCOUNT = 1;\n"
                + "_assert RESULT.ROWS[0][1] = 'alpha';\n"
                + "_assert RESULT.HEADERS[1] = 'name';\n"
                + "_assert {% 3==3 %};\n"
                + "_assert RESULT.STATUS CONTAINS 'selected';\n");

        assertEquals(0, code);
        assertEquals(5, countOccurrences(harness.stdout(), "Assert successful."), harness.stdout());
    }

    @Test
    @DisplayName("_ASSERT 带断言名：状态文案含 [名字]")
    void assertWithName() {
        int code = harness.run("_assert 1 = 1, mycheck;\n");

        assertEquals(0, code);
        assertTrue(harness.stdout().contains("Assert [mycheck] successful."), harness.stdout());
    }

    @Test
    @DisplayName("_ASSERT 失败：状态文案进 stdout，同时按错误语句处理（stderr + 退出码 1）")
    void assertFails() {
        int code = harness.run("_assert 1 = 2, bad;\n");

        assertEquals(1, code);
        assertTrue(harness.stdout().contains("Assert [bad] fail."), harness.stdout());
        assertTrue(harness.stderr().contains("Assert [bad] fail."), harness.stderr());
    }

    @Test
    @DisplayName("_ASSERT 形态非法：SyntaxError 文案，且不抛出异常")
    void assertSyntaxError() {
        int code = harness.run("_assert RESULT.NOSUCH = 1;\n");

        assertEquals(1, code);
        assertTrue(harness.stdout().contains("Assert fail. SyntaxError =>"), harness.stdout());
    }

    // ------------------------------------------------------------------- WHENEVER

    @Test
    @DisplayName("_WHENEVER ERROR CONTINUE：出错后继续跑完，退出码为 1")
    void wheneverContinueKeepsRunning() {
        harness.sql.setError("select broken", "ERROR: boom");

        int code = harness.run("_whenever error continue\nselect broken;\n_assert 1 = 1;\n");

        assertEquals(1, code);
        assertTrue(harness.stdout().contains("Assert successful."), harness.stdout());
    }

    @Test
    @DisplayName("_WHENEVER ERROR EXIT 7：第一次出错就立刻以 7 结束，后续语句不执行")
    void wheneverExitStopsImmediately() {
        harness.sql.setError("select broken", "ERROR: boom");

        int code = harness.run("_whenever error exit 7\nselect broken;\n_assert 1 = 1;\n");

        assertEquals(7, code);
        assertFalse(harness.stdout().contains("Assert successful."), harness.stdout());
    }

    // ------------------------------------------------------------------ 退出码

    @Test
    @DisplayName("_EXIT n / _QUIT n：立刻以 n 结束，后续语句不执行")
    void exitStopsWithCode() {
        // 退出是"整次运行"的状态，因此每条脚本用独立的夹具
        assertEquals(5, harness.run("_assert 1 = 1;\n_exit 5\n"));

        Harness quit = new Harness(tempDir);
        try {
            assertEquals(0, quit.run("_quit\n"));
        } finally {
            quit.close();
        }

        Harness neverReached = new Harness(tempDir);
        try {
            assertEquals(3, neverReached.run("_exit 3\n_assert 1 = 2;\n"));
            assertFalse(neverReached.stdout().contains("Assert"), neverReached.stdout());
        } finally {
            neverReached.close();
        }
    }

    @Test
    @DisplayName("显式退出码优先于错误计数")
    void explicitExitCodeWins() {
        harness.sql.setError("select broken", "ERROR: boom");

        int code = harness.run("select broken;\n_exit 9\n");

        assertEquals(9, code);
    }

    // -------------------------------------------------------------------- SPOOL

    @Test
    @DisplayName("_SPOOL：数据与状态行同时写 stdout 与文件；停止后不再写")
    void spoolTeesOutput() throws Exception {
        String script = "_spool spool.txt\n"
                + "_echo title\nhello\nworld\necho off\n"
                + "_spool\n"
                + "_echo title2\nafter\necho off\n";

        int code = harness.run(script);

        assertEquals(0, code);
        String spooled = Files.readString(tempDir.resolve("spool.txt"));
        assertTrue(spooled.contains("hello\nworld"), "spool 内容: " + spooled);
        assertTrue(spooled.contains("Spool started ["), "spool 内容: " + spooled);
        assertTrue(spooled.contains("Spool stopped."), "spool 内容: " + spooled);
        assertFalse(spooled.contains("after"), "停止之后的数据不得进 spool: " + spooled);
        assertTrue(harness.stdout().contains("after"), harness.stdout());
        // 错误不写 spool（spool 是数据通道）
        assertEquals(-1, spooled.indexOf("ERROR"), "spool 里不得有错误文本: " + spooled);
    }

    @Test
    @DisplayName("_SPOOL OFF 按用户本意停止 spool，不生成名为 off 的文件")
    void spoolOffStopsSpooling() throws Exception {
        int code = harness.run("_spool spool.txt\n"
                + "_echo t\nhello\necho off\n"
                + "_spool off\n"
                + "_echo t2\nafter\necho off\n");

        assertEquals(0, code);
        String spooled = Files.readString(tempDir.resolve("spool.txt"));
        assertTrue(spooled.contains("hello"), "spool 内容: " + spooled);
        assertTrue(spooled.contains("Spool stopped."), "spool 内容: " + spooled);
        assertFalse(spooled.contains("after"), "停止之后的数据不得进 spool: " + spooled);
        assertFalse(Files.exists(tempDir.resolve("off")), "'off' 不得再被当成文件名");
    }

    @Test
    @DisplayName("_SPOOL OFF 与无参 _SPOOL 等价：没在 spool 时给 'Spool is not active.'")
    void spoolOffWithoutSpoolingIsReported() {
        int code = harness.run("_spool off\n");

        assertEquals(0, code);
        assertTrue(harness.stdout().contains("Spool is not active."), harness.stdout());
    }

    @Test
    @DisplayName("要输出到名为 off 的文件：写路径（_spool ./off）仍然可达")
    void spoolToFileNamedOffUsesAPath() throws Exception {
        int code = harness.run("_spool ./off\n_echo t\nhello\necho off\n_spool\n");

        assertEquals(0, code);
        assertTrue(Files.isRegularFile(tempDir.resolve("off")), "./off 应当仍然指向名为 off 的文件");
        assertTrue(Files.readString(tempDir.resolve("off")).contains("hello"));
    }

    @Test
    @DisplayName("_SPOOL OFF 大小写不敏感：_SPOOL OFF / _spool Off 都是停 spool")
    void spoolOffIsCaseInsensitive() {
        int code = harness.run("_spool out.txt\n_spool OFF\n");

        assertEquals(0, code);
        assertTrue(harness.stdout().contains("Spool stopped."), harness.stdout());
        assertFalse(Files.exists(tempDir.resolve("OFF")));
    }

    @Test
    @DisplayName("_SPOOL 打开失败：可读错误而不是异常")
    void spoolOpenFailure() {
        int code = harness.run("_spool no-such-dir/x.txt\n");

        assertEquals(1, code);
        assertTrue(harness.stderr().contains("Cannot open spool file ["), harness.stderr());
    }

    // --------------------------------------------------------------------- ECHO

    @Test
    @DisplayName("_ECHO：块内容作为数据行输出")
    void echoPrintsBlock() {
        assertEquals(0, harness.run("_echo title\nline1\nline2\necho off\n"));
        assertTrue(harness.stdout().contains("line1\nline2\n"), harness.stdout());
    }

    @Test
    @DisplayName("_ECHO 的块为空（`_echo title` 紧跟 `echo off`）：分析器判为未完成，如实报 Incomplete statement")
    void echoWithoutBlockIsIncomplete() {
        // 词法上 ECHO_OFF 需要"前置换行"，因此空块永远凑不出完整语句（引擎不改分析器，如实报错）
        int code = harness.run("_echo only-title\necho off\n");

        assertEquals(1, code);
        assertTrue(harness.stderr().contains("Incomplete statement at the end of script"),
                harness.stderr());
    }

    // -------------------------------------------------------------------- START

    @Test
    @DisplayName("_START：子脚本读到自己的 ARGVn，父脚本的 ARGVn 恢复")
    void startPassesArgvAndRestoresParent() throws Exception {
        Files.writeString(tempDir.resolve("child.sql"),
                "_echo child\nchild={{ARGV1}}/{{ARGV2}}\necho off\n");
        String script = "_echo p\nparent={{ARGV1}}\necho off\n"
                + "_start child.sql C1 C2\n"
                + "_echo p2\nparent2={{ARGV1}}\necho off\n";

        int code = harness.run(script, List.of("P1"));

        assertEquals(0, code);
        assertTrue(harness.stdout().contains("parent=P1"), harness.stdout());
        assertTrue(harness.stdout().contains("child=C1/C2"), harness.stdout());
        assertTrue(harness.stdout().contains("parent2=P1"), harness.stdout());
    }

    @Test
    @DisplayName("_START 找不到脚本：可读错误")
    void startMissingScript() {
        int code = harness.run("_start no-such.sql\n");

        assertEquals(1, code);
        assertTrue(harness.stderr().contains("Script file [no-such.sql] does not exist."), harness.stderr());
    }

    @Test
    @DisplayName("_START 递归过深：给可读错误而不是栈溢出")
    void startRecursionIsLimited() throws Exception {
        Files.writeString(tempDir.resolve("self.sql"), "_start self.sql\n");

        int code = harness.run("_start self.sql\n");

        assertEquals(1, code);
        assertEquals(1, countOccurrences(harness.stderr(), "nesting is too deep"), harness.stderr());
    }

    // ---------------------------------------------------------------- SET / LOAD

    @Test
    @DisplayName("_SET 无参打印选项表；未知选项/非法取值给可读错误")
    void setOptions() {
        assertEquals(0, harness.run("_set\n"));
        assertTrue(harness.stdout().contains("Current set options:"), harness.stdout());
        assertTrue(harness.stdout().contains("feedback"), harness.stdout());
        assertTrue(harness.stdout().contains("autocommit"), harness.stdout());

        assertEquals(1, harness.run("_set BOGUS 1\n"));
        assertTrue(harness.stderr().contains("Unknown set option [BOGUS]."), harness.stderr());

        Harness third = new Harness(tempDir);
        try {
            assertEquals(1, third.run("_set FEEDBACK MAYBE\n"));
            assertTrue(third.stderr().contains("requires ON or OFF"), third.stderr());
        } finally {
            third.close();
        }
    }

    @Test
    @DisplayName("_SET @name 设变量、_SET AUTOCOMMIT 传到执行层")
    void setVariableAndAutoCommit() {
        assertEquals(0, harness.run("_set @who world\n_echo t\nhello {{who}}\necho off\n"));
        assertTrue(harness.stdout().contains("hello world"), harness.stdout());

        assertEquals(0, harness.run("_set AUTOCOMMIT OFF\n"));
        assertFalse(harness.sql.isAutoCommit());

        Harness third = new Harness(tempDir);
        try {
            assertEquals(1, third.run("_set @x\n"));
            assertTrue(third.stderr().contains("Missing value for variable [x]."), third.stderr());
        } finally {
            third.close();
        }
    }

    @Test
    @DisplayName("_LOAD MAP：文件不存在给可读错误；存在则登记规则")
    void loadMap() throws Exception {
        assertEquals(1, harness.run("_load map nope.map\n"));
        assertTrue(harness.stderr().contains("Map file ["), harness.stderr());

        Files.writeString(tempDir.resolve("rules.map"), "#.^who$:\nworld\n#.\n");
        Harness second = new Harness(tempDir);
        try {
            assertEquals(0, second.run("_load map rules.map\n_echo t\nhello {{who}}\necho off\n"));
            assertTrue(second.stdout().contains("hello world"), second.stdout());
        } finally {
            second.close();
        }
    }

    // ------------------------------------------------------------- CONNECT/SESSION

    @Test
    @DisplayName("_CONNECT/_DISCONNECT/_SESSION 走同一条输出路径（fake 执行层）")
    void connectDisconnectAndSession() {
        int code = harness.run("_connect 127.0.0.1:43175/db1\n"
                + "_session save main\n"
                + "_disconnect\n");

        assertEquals(0, code);
        assertEquals("127.0.0.1", harness.sql.connects.get(0).get("host"));
        assertTrue(harness.stdout().contains("Database connected."), harness.stdout());
        assertTrue(harness.stdout().contains("Session save [main]."), harness.stdout());
        assertTrue(harness.stdout().contains("Database disconnected."), harness.stdout());

        Harness second = new Harness(tempDir);
        try {
            assertEquals(1, second.run("_disconnect\n"));
            assertTrue(second.stderr().contains("Not connected."), second.stderr());
        } finally {
            second.close();
        }
    }

    // ------------------------------------------------------------------- COMPARE

    @Test
    @DisplayName("_COMPARE 有差异：差异表 + Compare failed. + 退出码 1；相同则成功")
    void compareDrivesExitCode() throws Exception {
        Files.writeString(tempDir.resolve("work.txt"), "Hello\nChinA\nRussia\nAmerica\n");
        Files.writeString(tempDir.resolve("ref.txt"), "Hello\nChina\nAmerica\nFrance\n");

        int code = harness.run("_compare work.txt ref.txt NOCASE\n");

        assertEquals(1, code);
        assertTrue(harness.stdout().contains("Compare failed."), harness.stdout());
        assertTrue(harness.stdout().contains("Russia"), harness.stdout());

        Harness second = new Harness(tempDir);
        try {
            Files.writeString(tempDir.resolve("same1.txt"), "a\nb\n");
            Files.writeString(tempDir.resolve("same2.txt"), "a\nb\n");
            assertEquals(0, second.run("_compare same1.txt same2.txt\n"));
            assertTrue(second.stdout().contains("Compare successful."), second.stdout());
        } finally {
            second.close();
        }
    }

    // ---------------------------------------------------------------- 其它小命令

    @Test
    @DisplayName("_HELP：总览与主题；未知主题可读错误")
    void help() {
        assertEquals(0, harness.run("_help\n"));
        assertTrue(harness.stdout().contains("Available commands:"), harness.stdout());

        Harness second = new Harness(tempDir);
        try {
            assertEquals(0, second.run("_help ASSERT\n"));
            assertTrue(second.stdout().contains("_ASSERT"), second.stdout());
        } finally {
            second.close();
        }

        Harness third = new Harness(tempDir);
        try {
            assertEquals(1, third.run("_help NOPE\n"));
            assertTrue(third.stderr().contains("Unknown help topic [NOPE]."), third.stderr());
        } finally {
            third.close();
        }
    }

    @Test
    @DisplayName("_HELP：总览与主题里不再出现已删除的命令（_LOAD JDBCDRIVER / _JOB REGISTER / /mem）")
    void helpNeverMentionsRemovedCommands() {
        StringBuilder overview = new StringBuilder();
        assertEquals(0, harness.run("_help\n"));
        overview.append(harness.stdout());
        // 每个主题单独跑一遍：已删除的命令不得从任何一条帮助里漏出来
        for (String topic : new String[] {"CONNECT", "LOAD", "JOB", "SET", "SPOOL", "START",
                "COMPARE", "ASSERT", "WHENEVER", "ECHO", "HOST", "SESSION"}) {
            Harness topicHarness = new Harness(tempDir);
            try {
                assertEquals(0, topicHarness.run("_help " + topic + "\n"), topic);
                overview.append(topicHarness.stdout());
            } finally {
                topicHarness.close();
            }
        }
        String help = overview.toString();
        for (String gone : new String[] {"JDBCDRIVER", "REGISTER", "DEREGISTER", "/mem"}) {
            assertFalse(help.contains(gone),
                    "_HELP 里不得再出现已删除的命令/写法 [" + gone + "]:\n" + help);
        }
        // 带 scheme 的写法绝不能当示例；帮助里只陈述"其他形式会报无效连接串"
        assertFalse(help.contains("_CONNECT jdbc:slackerdb:"),
                "_HELP 里不得把带 scheme 的写法当示例:\n" + help);
        assertTrue(help.contains("Invalid connection string [...]"),
                "_HELP 里应当说明其他形式会报无效连接串:\n" + help);
        // 现行写法要在帮助里说清楚
        assertTrue(help.contains("_CONNECT <host>[:<port>][/<service>]"),
                "帮助里应当给出无 scheme 的 _CONNECT 写法:\n" + help);
    }

    @Test
    @DisplayName("_USE SQL：状态行；_SLEEP 0 可用、非法时间给可读错误")
    void useAndSleep() {
        assertEquals(0, harness.run("_use sql\n_sleep 0\n"));
        assertTrue(harness.stdout().contains("Namespace [SQL] selected."), harness.stdout());

        Harness second = new Harness(tempDir);
        try {
            assertEquals(1, second.run("_sleep abc\n"));
            assertTrue(second.stderr().contains("Invalid sleep time [abc]."), second.stderr());
        } finally {
            second.close();
        }
    }

    @Test
    @DisplayName("_HOST：stdout 逐行进数据通道；非 0 退出码计一次错误")
    void hostCommand() {
        assertEquals(0, harness.run("_host echo dbcli-host-ok\n"));
        assertTrue(harness.stdout().contains("dbcli-host-ok"), harness.stdout());

        Harness second = new Harness(tempDir);
        try {
            assertEquals(1, second.run("_host exit 3\n"));
            assertTrue(second.stderr().contains("finished with exit code [3]"), second.stderr());
        } finally {
            second.close();
        }
    }

    @Test
    @DisplayName("_SLEEP 是可中断的长操作：中断线程后立刻返回，并把 'Sleep interrupted.' 记成一次错误")
    void sleepIsInterruptible() throws Exception {
        try (Harness harness = new Harness(tempDir)) {
            java.util.concurrent.atomic.AtomicInteger exitCode = new java.util.concurrent.atomic.AtomicInteger(-1);
            Thread worker = new Thread(() -> exitCode.set(harness.run("_sleep 5\n")), "dbcli-sleep-probe");
            worker.start();
            Thread.sleep(300L);                    // 先让它真的睡进去
            long startedAt = System.nanoTime();
            worker.interrupt();
            worker.join(5_000L);

            assertFalse(worker.isAlive(), "中断之后 _SLEEP 必须立刻返回，而不是把 5 秒睡满");
            long elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L;
            assertTrue(elapsedMillis < 3_000L, "被中断的睡眠应当很快结束，实际 " + elapsedMillis + "ms");
            assertTrue(harness.stderr().contains("Sleep interrupted."), harness.stderr());
            assertEquals(1, exitCode.get(), "被中断的睡眠按一次错误计（退出码 1）");
        }
    }

    @Test
    @DisplayName("_HOST 是可中断的长操作：中断线程后销毁本地子进程并如实报告")
    void hostCommandIsInterruptible() throws Exception {
        // 跨平台的长命令：Windows 的 ping -n 6 约 5 秒，POSIX 的 sleep 6 就是 6 秒
        String longCommand = org.slackerdb.common.utils.OSUtil.isWindows()
                ? "ping -n 6 127.0.0.1"
                : "sleep 6";
        try (Harness harness = new Harness(tempDir)) {
            java.util.concurrent.atomic.AtomicInteger exitCode = new java.util.concurrent.atomic.AtomicInteger(-1);
            Thread worker = new Thread(() -> exitCode.set(harness.run("_host " + longCommand + "\n")),
                    "dbcli-host-probe");
            worker.start();
            Thread.sleep(500L);                    // 让子进程真的跑起来
            long startedAt = System.nanoTime();
            worker.interrupt();
            worker.join(10_000L);

            assertFalse(worker.isAlive(), "中断之后 _HOST 必须立刻返回（子进程已被销毁）");
            long elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L;
            assertTrue(elapsedMillis < 5_000L, "被中断的本地命令应当很快结束，实际 " + elapsedMillis + "ms");
            assertTrue(harness.stderr().contains("Host command interrupted ["),
                    "应当如实报告本地命令被中断: " + harness.stderr());
        }
    }

    @Test
    @DisplayName("_ECHO 里的变量替换：{{}} 与 ${} 两种写法都认")
    void echoResolvesVariables() {
        int code = harness.run("_set @a 1\n_echo t\nA={{a}} B=${a} C={{unknown}}\necho off\n");

        assertEquals(0, code);
        assertTrue(harness.stdout().contains("A=1 B=1 C={{unknown}}"), harness.stdout());
    }

    @Test
    @DisplayName("非法替换目标（表达式）：可读错误 + 该语句不执行")
    void illegalVariableExpressionIsReported() {
        int code = harness.run("_set @one 1\n_assert {{one+1}} = 2;\n");

        assertEquals(1, code);
        assertTrue(harness.stderr().contains("Unsupported variable expression [{{one+1}}]"),
                harness.stderr());
        assertFalse(harness.stdout().contains("Assert"), "该语句不得被执行: " + harness.stdout());
    }

    // -------------------------------------------------------------------- 工具

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int index = text.indexOf(needle);
        while (index >= 0) {
            count++;
            index = text.indexOf(needle, index + needle.length());
        }
        return count;
    }

    @Test
    @DisplayName("回归：断言失败不能被 _exit 0 掩盖（否则 CI 会把失败脚本判为通过）")
    void assertionFailureIsNotMaskedByExitZero() {
        try (Harness harness = new Harness(tempDir)) {
            int code = harness.run("""
                    _assert 1 = 2, shouldFail
                    _exit 0
                    """);
            assertEquals(1, code, "已经发生错误时，显式 _exit 0 也必须得到非 0 退出码");
        }
    }

    @Test
    @DisplayName("回归：显式非 0 退出码优先于错误计数（_exit 3 ⇒ 3、有错时 _exit 7 ⇒ 7）")
    void explicitNonZeroExitCodeWins() {
        // 每次运行用独立的 Harness：ScriptContext 是"一次运行"的状态，退出请求会留在里面
        try (Harness harness = new Harness(tempDir)) {
            assertEquals(3, harness.run("_exit 3\n"), "显式失败码应当原样返回");
        }
        try (Harness harness = new Harness(tempDir)) {
            assertEquals(7, harness.run("_assert 1 = 2, x\n_exit 7\n"), "显式失败码优先于错误计数 1");
        }
    }

    @Test
    @DisplayName("回归：脚本带 UTF-8 BOM 也能正常执行（Windows 工具默认会写 BOM）")
    void utf8BomIsTolerated() throws Exception {
        byte[] body = "_sleep 0\n_exit 0\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] withBom = new byte[body.length + 3];
        withBom[0] = (byte) 0xEF;
        withBom[1] = (byte) 0xBB;
        withBom[2] = (byte) 0xBF;
        System.arraycopy(body, 0, withBom, 3, body.length);
        java.nio.file.Path script = tempDir.resolve("bom.sql");
        java.nio.file.Files.write(script, withBom);

        try (Harness harness = new Harness(tempDir)) {
            assertEquals(0, harness.runner.runFile(script, List.of()), "带 BOM 的脚本应当正常跑完");
            assertEquals("", harness.stderr(), "不应因 BOM 报语法错误");
        }
    }

    // -------------------------------------------------- 通用 SQL / 美元引号体

    @Test
    @DisplayName("美元引号体：函数体里的 ';' 不切分，整条语句一次执行")
    void dollarQuotedFunctionIsOneStatement() {
        String script = "create or replace function f() returns int as $$\n"
                + "begin\n"
                + "  return 1;\n"
                + "end;\n"
                + "$$ language plpgsql;\n"
                + "select 1;\n";

        int code = harness.run(script);

        assertEquals(0, code, harness.stderr());
        assertEquals(List.of(
                        "create or replace function f() returns int as $$\nbegin\n  return 1;\nend;\n$$ language plpgsql",
                        "select 1"),
                harness.sql.statements);
    }

    @Test
    @DisplayName("DO $$…$$：函数体里的 ';' 与行首 '/' 都不切分")
    void dollarQuotedDoBlockIsOneStatement() {
        String script = "do $$ begin\n  raise notice 'x';\nend;\n$$;\nselect 1;\n";

        int code = harness.run(script);

        assertEquals(0, code, harness.stderr());
        assertEquals(List.of("do $$ begin\n  raise notice 'x';\nend;\n$$", "select 1"),
                harness.sql.statements);
    }

    @Test
    @DisplayName("通用 SQL（WITH / TRUNCATE / BEGIN;）整条执行，BEGIN; 的终结符不进语句原文")
    void genericStatementsAreExecuted() {
        String script = "with cte as (select 1 as x) select * from cte;\n"
                + "truncate table t;\n"
                + "begin;\n"
                + "commit;\n";

        int code = harness.run(script);

        assertEquals(0, code, harness.stderr());
        assertEquals(List.of("with cte as (select 1 as x) select * from cte", "truncate table t",
                "begin", "commit"), harness.sql.statements);
    }

    @Test
    @DisplayName("没写完的语句不会被执行：美元引号没闭合时缓冲留着（续行提示），脚本末尾如实报错")
    void unclosedDollarQuoteIsReportedAsIncomplete() {
        int code = harness.run("do $$\nbegin\n  raise notice 'x';\n");

        assertEquals(1, code, "脚本末尾还有没写完的语句应当失败");
        assertTrue(harness.sql.statements.isEmpty(), "未写完的语句不能被执行: " + harness.sql.statements);
        assertTrue(harness.stderr().contains("Incomplete statement"), harness.stderr());
    }

    @Test
    @DisplayName("COPY … FROM '<文件>'：服务端读文件，语句照原样执行")
    void copyFromServerFileIsExecuted() {
        int code = harness.run("copy t from '/tmp/a.csv' with (format csv);\n");

        assertEquals(0, code, harness.stderr());
        assertEquals(List.of("copy t from '/tmp/a.csv' with (format csv)"), harness.sql.statements);
    }

    @Test
    @DisplayName("COPY … FROM STDIN：客户端明确拒绝（不把会挂住的语句发给服务端）")
    void copyFromStdinIsRefused() {
        int code = harness.run("copy t from stdin;\n");

        assertEquals(1, code, "被拒绝的语句算一次错误");
        assertTrue(harness.sql.statements.isEmpty(),
                "COPY … FROM STDIN 不应到达执行层: " + harness.sql.statements);
        assertTrue(harness.stderr().contains("COPY ... FROM STDIN"), harness.stderr());
    }

    /** 测试用的小夹具：假执行层 + 两个内存流 + 一个临时工作目录。 */
    private static final class Harness implements AutoCloseable {

        private final FakeSqlExecutor sql = new FakeSqlExecutor();
        private final StringWriter out = new StringWriter();
        private final StringWriter err = new StringWriter();
        private final ScriptContext context;
        private final ScriptRunner runner;

        Harness(Path workingDirectory) {
            this(workingDirectory, Map.of(), false);
        }

        Harness(Path workingDirectory, Map<String, String> variables, boolean silent) {
            VariableResolver resolver = new VariableResolver(variables);
            this.context = new ScriptContext(sql, new ScriptOutput(new PrintWriter(out, true),
                    new PrintWriter(err, true), silent), resolver, workingDirectory);
            this.runner = new ScriptRunner(context);
        }

        int run(String script) {
            return runner.runText(script, "<test>", List.of());
        }

        int run(String script, List<String> argv) {
            return runner.runText(script, "<test>", argv);
        }

        String stdout() {
            return out.toString();
        }

        String stderr() {
            return err.toString();
        }

        @Override
        public void close() {
            context.close();
        }
    }
}
