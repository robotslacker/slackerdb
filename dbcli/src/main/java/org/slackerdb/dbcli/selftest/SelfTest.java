package org.slackerdb.dbcli.selftest;

import org.slackerdb.common.utils.AppDaemon;
import org.slackerdb.dbcli.assertion.AssertEvaluator;
import org.slackerdb.dbcli.assertion.ResultModel;
import org.slackerdb.dbcli.common.CommandOutcome;
import org.slackerdb.dbcli.compare.CompareCommandDispatcher;
import org.slackerdb.dbcli.compare.CompareReporter;
import org.slackerdb.dbcli.daemon.PidFile;
import org.slackerdb.dbcli.engine.ScriptContext;
import org.slackerdb.dbcli.engine.ScriptOutput;
import org.slackerdb.dbcli.engine.ScriptRunner;
import org.slackerdb.dbcli.engine.StatementSplitter;
import org.slackerdb.dbcli.engine.VariableResolver;
import org.slackerdb.dbcli.rendezvous.SqliteRendezvous;
import org.slackerdb.dbcli.report.StatementLog;
import org.slackerdb.dbcli.script.SqlAnalyzer;
import org.slackerdb.dbcli.sql.JdbcSqlExecutor;
import org.slackerdb.dbcli.sql.SqlExecutor;
import org.slackerdb.dbcli.sql.SqlTableRenderer;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@code dbcli --selftest}：内建自检（§3.3 运行形态表的"自检"一行）。
 *
 * <h2>它解决什么问题</h2>
 * <p>现场排错时第一个要回答的问题是"是客户端坏了，还是服务端/脚本/环境的问题"。自检把
 * <b>不依赖服务端</b>的那些契约（分析器/IR、表格与状态行渲染、断言求值、比对、退出码规则、
 * 一行多语句切分、{@code --logfile} 列形状、{@code --daemon} 的取值校验与 pidfile 读写、
 * {@code _JOB} 的同步屏障）当场跑一遍，
 * 逐项打印 {@code PASS}/{@code FAIL}，有任何 FAIL 就以非 0 退出。默认 <b>hermetic</b>：
 * 不碰网络、不碰数据库、**不起任何后台进程**（作业是当前 JVM 里的 daemon 线程，不是子进程）；
 * 只有同时给了 {@code --logon} 才追加一项真实连接与查询
 * （否则那一项根本不出现）。</p>
 *
 * <h2>输出去哪</h2>
 * <p>{@code PASS}/{@code FAIL} 行是这条命令的<b>产物</b>，因此走 stdout；退出码 0/1 表达结果。</p>
 *
 * <h2>为什么用真实的 {@link ScriptRunner}</h2>
 * <p>退出码规则（{@code _EXIT} 优先、{@code _EXIT 0} 掩盖不了错误）是引擎行为，
 * 只有真的跑一遍脚本才算验证；这里用一个"没有数据库"的 {@link SqlExecutor} 实现，
 * 于是 SQL 失败路径也能在没有服务端的情况下被验证。</p>
 */
public final class SelfTest {

    /** 自检里用的工作目录前缀（结束时会删掉）。 */
    private static final String TEMP_PREFIX = "dbcli-selftest";

    private final PrintWriter out;

    private int checks;

    private int failures;

    private SelfTest(PrintWriter out) {
        this.out = out;
    }

    /**
     * 跑一遍自检。
     *
     * @param out   {@code PASS}/{@code FAIL} 的去处（stdout）
     * @param logon {@code --logon} 的值（null 表示不做数据库检查）
     * @return 进程退出码：全部通过 0，有失败 1
     */
    public static int run(PrintWriter out, String logon) {
        SelfTest selfTest = new SelfTest(out);
        Path tempDirectory = null;
        try {
            tempDirectory = Files.createTempDirectory(TEMP_PREFIX);
            selfTest.analyzerChecks();
            selfTest.splitterChecks();
            selfTest.rendererChecks();
            selfTest.assertChecks();
            selfTest.compareChecks(tempDirectory);
            selfTest.exitCodeChecks(tempDirectory);
            selfTest.logChecks(tempDirectory);
            selfTest.daemonChecks(tempDirectory);
            selfTest.jobBarrierCheck(tempDirectory);
            selfTest.rendezvousCheck(tempDirectory);
            if (logon != null && !logon.isBlank()) {
                selfTest.databaseCheck(logon, tempDirectory);
            }
        } catch (IOException | RuntimeException unexpected) {
            selfTest.fail("self test harness", unexpected);
        } finally {
            deleteRecursively(tempDirectory);
        }
        selfTest.out.println("Self test " + (selfTest.failures == 0 ? "successful" : "failed")
                + " (" + selfTest.checks + " check" + (selfTest.checks == 1 ? "" : "s")
                + ", " + selfTest.failures + " failed).");
        selfTest.out.flush();
        return selfTest.failures == 0 ? 0 : 1;
    }

    // ------------------------------------------------------------------ 各项检查

    private void analyzerChecks() {
        check("analyzer: 'select 1;' is one finished statement", () -> {
            SqlAnalyzer.Result result = SqlAnalyzer.analyze("select 1;");
            expect(result.isFinished(), "the statement should be finished");
            expect(result.errorCode() == 0, "errorCode should be 0, got " + result.errorCode());
            expect("SELECT".equals(result.parsedObject().get("name")), "IR name should be SELECT");
            expect("select 1".equals(result.parsedObject().get("statement")),
                    "IR statement should be 'select 1', got [" + result.parsedObject().get("statement") + "]");
        });
        check("analyzer: a statement without ';' stays unfinished", () -> {
            SqlAnalyzer.Result result = SqlAnalyzer.analyze("select 1");
            expect(!result.isFinished(), "a statement without the terminator must be unfinished");
        });
        check("analyzer: '_ASSERT {% 3==3 %}' gives the frozen braces IR shape", () -> {
            SqlAnalyzer.Result result = SqlAnalyzer.analyze("_assert {% 3==3 %};");
            expect(result.isFinished(), "the assert should be finished");
            expect("ASSERT".equals(result.parsedObject().get("name")), "IR name should be ASSERT");
            // §4.2：`{% %}` 外观**保留内侧两端空格**（壳被剥掉、空格留下）
            expect(" 3==3 ".equals(result.parsedObject().get("expression")),
                    "expression should keep the inner spaces, got ["
                            + result.parsedObject().get("expression") + "]");
        });
    }

    private void splitterChecks() {
        check("splitter: one line with two statements gives two split points", () -> {
            List<Integer> points = StatementSplitter.topLevelSemicolons("select 1; select 2;");
            expect(points.size() == 2, "expected 2 split points, got " + points.size());
        });
        check("splitter: a ';' inside a string literal is not a separator", () -> {
            List<Integer> points = StatementSplitter.topLevelSemicolons("insert into t values ('a;b');");
            expect(points.size() == 1, "expected 1 split point, got " + points.size());
            expect(points.get(0) == "insert into t values ('a;b');".length(),
                    "the split point should be the trailing ';'");
        });
        check("splitter: a trailing comment is not a statement", () -> {
            expect(StatementSplitter.isBlankOrCommentOnly(" -- just a comment"),
                    "a comment-only remainder must be treated as empty");
        });
    }

    private void rendererChecks() {
        check("renderer: table contract (borders, header, row numbers)", () -> {
            List<String> lines = SqlTableRenderer.renderTab(List.of("ID"), List.of("INTEGER"),
                    List.of(List.of(3)), 0);
            List<String> expected = List.of(
                    "+--------+----+",
                    "|   ##   | ID |",
                    "+--------+----+",
                    "|      1 |  3 |",
                    "+--------+----+");
            expect(expected.equals(lines), "table rendering differs: " + lines);
        });
        check("renderer: status line contract ('0 row affected.', singular)", () -> {
            expect("0 row affected.".equals(SqlTableRenderer.statusLine(false, 0, false, true, false)),
                    "0 rows must use the singular form");
            expect("2 rows selected.".equals(SqlTableRenderer.statusLine(true, 2, false, true, false)),
                    "2 rows must use the plural form");
            expect(SqlTableRenderer.statusLine(true, 1, false, false, false) == null,
                    "feedback off must print no status line");
        });
    }

    private void assertChecks() {
        check("assert: a passing assertion reports 'Assert successful.'", () -> {
            AssertEvaluator.Verdict verdict = AssertEvaluator.evaluate("1 = 1", ResultModel.empty(), null);
            expect(verdict.passed(), "1 = 1 should pass");
            expect("Assert successful.".equals(verdict.status()),
                    "unexpected status: " + verdict.status());
        });
        check("assert: a failing assertion reports 'Assert [name] fail.'", () -> {
            AssertEvaluator.Verdict verdict = AssertEvaluator.evaluate("1 = 2", ResultModel.empty(), "check");
            expect(!verdict.passed(), "1 = 2 should fail");
            expect("Assert [check] fail.".equals(verdict.status()),
                    "unexpected status: " + verdict.status());
        });
        check("assert: an illegal assertion reports SyntaxError instead of throwing", () -> {
            AssertEvaluator.Verdict verdict =
                    AssertEvaluator.evaluate("RESULT.NOSUCH = 1", ResultModel.empty(), null);
            expect(!verdict.passed(), "an unknown selector must fail");
            expect(verdict.status() != null && verdict.status().startsWith("Assert fail. SyntaxError =>"),
                    "unexpected status: " + verdict.status());
        });
    }

    private void compareChecks(Path workingDirectory) throws IOException {
        Path work = workingDirectory.resolve("work.txt");
        Path same = workingDirectory.resolve("same.txt");
        Path other = workingDirectory.resolve("other.txt");
        Files.writeString(work, "alpha\nbeta\n");
        Files.writeString(same, "alpha\nbeta\n");
        Files.writeString(other, "alpha\ngamma\n");

        check("compare: identical files report 'Compare successful.'", () -> {
            List<CommandOutcome> outcomes = compare("work.txt", "same.txt", workingDirectory);
            expect(hasStatus(outcomes, CompareReporter.STATUS_SUCCESSFUL),
                    "expected [" + CompareReporter.STATUS_SUCCESSFUL + "], got " + outcomes);
        });
        check("compare: different files report 'Compare failed.' with a difference table", () -> {
            List<CommandOutcome> outcomes = compare("work.txt", "other.txt", workingDirectory);
            expect(hasStatus(outcomes, CompareReporter.STATUS_FAILED),
                    "expected [" + CompareReporter.STATUS_FAILED + "], got " + outcomes);
            expect(hasTable(outcomes), "a difference table should be part of the result");
        });
    }

    private void exitCodeChecks(Path workingDirectory) {
        check("exit code: a failing SQL statement makes the run fail with 1", () -> {
            expect(runScript("select 1;\n", workingDirectory, StatementLog.disabled()) == 1,
                    "a failing statement must give exit code 1");
        });
        check("exit code: an explicit non-zero _EXIT wins", () -> {
            expect(runScript("_exit 3\n", workingDirectory, StatementLog.disabled()) == 3,
                    "_exit 3 must give exit code 3");
        });
        check("exit code: '_exit 0' cannot mask an earlier error", () -> {
            expect(runScript("_assert 1 = 2, bad\n_exit 0\n", workingDirectory, StatementLog.disabled()) == 1,
                    "an error must keep the exit code non-zero even with '_exit 0'");
        });
        check("exit code: an incomplete statement at the end of the script is an error", () -> {
            expect(runScript("select 1\n", workingDirectory, StatementLog.disabled()) == 1,
                    "an unterminated statement must give exit code 1");
        });
    }

    private void logChecks(Path workingDirectory) {
        check("logfile: one record per statement, with fixed columns", () -> {
            StringWriter writer = new StringWriter();
            StatementLog log = StatementLog.toWriter(writer, false);
            runScript("_assert 1 = 1;\n_assert 1 = 2, bad\n", workingDirectory, log);
            log.close();
            List<String> lines = List.of(writer.toString().split("\n", -1));
            expect(StatementLog.HEADER.equals(lines.get(0)), "unexpected header: " + lines.get(0));
            expect(lines.get(1).startsWith("1\tASSERT\t_assert 1 = 1;\tOK\t0\t-"),
                    "unexpected first record: " + lines.get(1));
            expect(lines.get(2).startsWith("2\tASSERT\t_assert 1 = 2, bad\tERROR\t1\t-"),
                    "unexpected second record: " + lines.get(2));
        });
    }

    /**
     * {@code --daemon} 的两项：取值判定（写错必须报错，不能静默当前台）与 pidfile 读写/存活判定。
     *
     * <p>刻意**不起后台进程**：这两项检查的是"参数与文件"这一层，起进程属于端到端行为，
     * 由 {@code CliDaemonTest} 用真实子进程覆盖。</p>
     */
    private void daemonChecks(Path workingDirectory) {
        check("daemon: --daemon accepts true/false and rejects anything else", () -> {
            expect(AppDaemon.parseDaemonFlag(null), "a bare --daemon means true");
            expect(AppDaemon.parseDaemonFlag("true"), "--daemon true must mean true");
            expect(!AppDaemon.parseDaemonFlag("false"), "--daemon false must mean false");
            try {
                AppDaemon.parseDaemonFlag("maybe");
                throw new SelfTestFailure("'--daemon maybe' must be rejected");
            } catch (IllegalArgumentException expected) {
                expect(expected.getMessage() != null && expected.getMessage().contains("--daemon"),
                        "unexpected message: " + expected.getMessage());
            }
        });
        check("daemon: the pid file round trips and reports liveness", () -> {
            PidFile pidFile = new PidFile(workingDirectory.resolve("selftest.pid"));
            long self = ProcessHandle.current().pid();
            pidFile.writeCurrent();
            Long read = pidFile.read();
            expect(read != null && read.longValue() == self,
                    "the pid file must give our own pid back, got " + read);
            expect(PidFile.isAlive(self), "the current process must count as alive");
            pidFile.deleteQuietly();
            expect(!pidFile.exists(), "the pid file must be gone after deleteQuietly");
        });
    }

    /**
     * {@code _JOB} 的**同步屏障**：作业线程在自己的脚本里等一个定时点，父脚本放行它。
     *
     * <p>这一项是线程模型的核心能力，也是最容易回归的地方：定时点是**进程内**的 latch，只有当作业
     * 与父脚本共享同一个 {@code JobManager} 时才跨得过去。检查因此走真实的引擎路径
     * （{@code CommandDispatcher} 自建管理器 + {@code ScriptJobExecutor} 起作业线程 + 真
     * {@code ScriptRunner}），只是不连任何数据库——脚本里只有 {@code _job}/{@code _echo}。</p>
     *
     * <p>两个方向都刻意用**大小写不一致**的写法（作业里 {@code timer:go} 等父脚本的 {@code GO}；
     * 父脚本 {@code TIMER:child_ready} 等作业的 {@code CHILD_READY}），并把"回显原样名字"一起断言，
     * 于是"点名不区分大小写"这条语义在 {@code --selftest} 里也有回归网。</p>
     *
     * <p>它**不起后台进程**、不碰网络：作业是当前 JVM 里的 daemon 线程，收尾时随上下文一起停掉。</p>
     */
    private void jobBarrierCheck(Path workingDirectory) {
        check("job: a job thread waits at a timer point and the parent releases it", () -> {
            String childName = "selftest-job-child.sql";
            Files.writeString(workingDirectory.resolve(childName), String.join("\n",
                    "_echo t", "child-entered", "echo off",
                    "_job timer CHILD_READY",
                    "_job wait timer:go timeout=10",
                    "_echo t", "child-released", "echo off",
                    ""));
            String parent = String.join("\n",
                    "_job jobmanager on",
                    "_job create CHILD script=" + childName,
                    "_job start CHILD",
                    "_job wait timer:child_ready timeout=10",
                    "_job timer GO",
                    "_job wait CHILD timeout=10",
                    "");

            StringWriter out = new StringWriter();
            StringWriter err = new StringWriter();
            try (SqlExecutor executor = new SelfTestSqlExecutor();
                 ScriptContext context = new ScriptContext(executor,
                         new ScriptOutput(new PrintWriter(out, true), new PrintWriter(err, true)),
                         new VariableResolver(Map.of()), workingDirectory)) {
                int code = new ScriptRunner(context).runText(parent, "<selftest-job>", List.of());
                expect(code == 0, "the parent script must succeed, got exit code " + code
                        + ", stderr: " + err);
            }
            String parentOut = out.toString();
            expect(parentOut.contains("Job [CHILD] started."), "unexpected stdout: " + parentOut);
            // 父脚本回显自己写的原样名字（小写 child_ready），而不是规范化后的 CHILD_READY
            expect(parentOut.contains("Timer point [child_ready] released."),
                    "the job should reach the barrier, stdout: " + parentOut);
            expect(parentOut.contains("Job [CHILD] finished with exit code 0."),
                    "the released job should finish, stdout: " + parentOut);
            String childOut = Files.readString(workingDirectory.resolve("CHILD.out"));
            expect(childOut.contains("child-released"),
                    "the job must run past the barrier, got: " + childOut);
            // 作业回显的也是它自己写的小写 go，而放行发生在父脚本的 GO 上
            expect(childOut.contains("Timer point [go] released."),
                    "the job must see its own lower case point name released, got: " + childOut);
        });
    }

    /**
     * 跨进程会合点（SQLite 同步库）的往返：**两份后端实例**（等价于父进程与作业进程各自打开同一个库）
     * 分别做"等待"与"放行"，外加"超时是正常结果"与"陈旧运行代号的放行不能冒充本次"两条纪律。
     *
     * <p>这里刻意**不起真子进程**（自检要快、要 hermetic）；真进程的语义由
     * {@code rendezvous.SqliteRendezvousTest} 用两个真实 JVM 覆盖，
     * 整条脚本路径（父脚本放行 → 子进程里的 {@code _job wait} 通过）由
     * {@code engine.CrossProcessJobBarrierTest} 覆盖。</p>
     */
    private void rendezvousCheck(Path workingDirectory) {
        check("job: the cross-process rendezvous file carries a release, a timeout and a generation wipe",
                () -> {
                    Path sync = workingDirectory.resolve(SqliteRendezvous.SYNC_DB_FILE_NAME);
                    String generation = "selftest-generation";
                    AtomicReference<Boolean> released = new AtomicReference<>();
                    try (SqliteRendezvous owner = SqliteRendezvous.create(sync, generation)) {
                        // 另一份实例（同代号）= 作业进程：它绝不能清掉父进程的放行状态
                        Thread waiter = new Thread(() -> {
                            try (SqliteRendezvous second = SqliteRendezvous.open(sync, generation)) {
                                second.arrive("GO", "WAITER");
                                released.set(second.await("GO", 10_000L));
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                        }, "selftest-rendezvous-waiter");
                        waiter.setDaemon(true);
                        waiter.start();

                        Thread.sleep(300L);
                        expect(!Boolean.TRUE.equals(released.get()), "没人放行时不该被放行");
                        owner.release("GO");
                        waiter.join(10_000L);
                        expect(!waiter.isAlive(), "放行之后等待方必须已经返回");
                        expect(Boolean.TRUE.equals(released.get()), "放行必须对另一份实例可见");
                        expect(!owner.await("NOBODY", 200L),
                                "没人放行的点必须超时返回 false（超时是正常结果，不是异常）");
                    }
                    expect(!Files.exists(sync), "建库者收尾时应当清理同步库");

                    try (SqliteRendezvous next = SqliteRendezvous.open(sync, "selftest-next-generation")) {
                        expect(!next.await("GO", 200L),
                                "上一次运行的放行绝不能冒充本次（陈旧行必须按运行代号清掉）");
                        next.release("GO");
                        expect(next.await("GO", 1_000L), "本次放行照常生效");
                    }
                    expect(Files.exists(sync), "非建库者（作业进程）不得删掉同步库");
                });
    }

    private void databaseCheck(String logon, Path workingDirectory) {
        check("database: connect with --logon and select 1", () -> {
            try (SqlExecutor executor = new JdbcSqlExecutor()) {
                try (ScriptContext context = new ScriptContext(executor,
                        new ScriptOutput(new PrintWriter(new StringWriter(), true),
                                new PrintWriter(new StringWriter(), true)),
                        new VariableResolver(Map.of()), workingDirectory)) {
                    int code = new ScriptRunner(context).runText("_connect " + logon,
                            "<selftest-logon>", List.of());
                    expect(code == 0, "connect failed with exit code " + code);
                    expect(executor.isConnected(), "the connection should be open");
                    ResultModel model = executor.execute("select 1 as one");
                    expect(model.errorCode() == 0, "select 1 failed: " + executor.lastError());
                    expect(model.rowCount() == 1, "select 1 should return one row, got " + model.rowCount());
                }
            }
        });
    }

    // ------------------------------------------------------------------ 小工具

    /**
     * 跑一小段脚本（用"没有数据库"的执行层）。
     *
     * @return 脚本退出码
     */
    private static int runScript(String script, Path workingDirectory, StatementLog log) {
        try (SqlExecutor executor = new SelfTestSqlExecutor();
             ScriptContext context = new ScriptContext(executor,
                     new ScriptOutput(new PrintWriter(new StringWriter(), true),
                             new PrintWriter(new StringWriter(), true)),
                     new VariableResolver(Map.of()), workingDirectory, log)) {
            return new ScriptRunner(context).runText(script, "<selftest>", List.of());
        }
    }

    /** 用真分析器把 {@code _compare <work> <ref>} 变成 IR，再走真分派器（不手工拼 IR，避免拼错键）。 */
    private static List<CommandOutcome> compare(String work, String reference, Path workingDirectory) {
        SqlAnalyzer.Result result = SqlAnalyzer.analyze("_compare " + work + " " + reference);
        expect(result.parsedObject() != null, "cannot analyze the compare command: " + result.errorMsg());
        return new CompareCommandDispatcher(workingDirectory).execute(result.parsedObject());
    }

    private static boolean hasStatus(List<CommandOutcome> outcomes, String text) {
        for (CommandOutcome outcome : outcomes) {
            if (outcome instanceof CommandOutcome.Status status && text.equals(status.text())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasTable(List<CommandOutcome> outcomes) {
        for (CommandOutcome outcome : outcomes) {
            if (outcome instanceof CommandOutcome.Table) {
                return true;
            }
        }
        return false;
    }

    /** 跑一项检查：异常（断言失败或意外异常）都算 FAIL，逐项打印，绝不中断后面的检查。 */
    private void check(String name, Check body) {
        checks++;
        try {
            body.run();
            out.println("PASS " + name);
        } catch (Throwable failure) {
            failures++;
            out.println("FAIL " + name + ": " + messageOf(failure));
        }
        out.flush();
    }

    /** 检查框架自身出问题（例如建临时目录失败）时的一条 FAIL。 */
    private void fail(String name, Throwable failure) {
        checks++;
        failures++;
        out.println("FAIL " + name + ": " + messageOf(failure));
        out.flush();
    }

    private static void expect(boolean condition, String detail) {
        if (!condition) {
            throw new SelfTestFailure(detail);
        }
    }

    private static String messageOf(Throwable failure) {
        String message = failure == null ? null : failure.getMessage();
        return message == null || message.isBlank() ? String.valueOf(failure) : message;
    }

    /** 递归删除自检产生的临时目录（删不掉就留着，自检本身不该因此失败）。 */
    private static void deleteRecursively(Path directory) {
        if (directory == null || !Files.isDirectory(directory)) {
            return;
        }
        List<Path> paths = new ArrayList<>();
        try (var walk = Files.walk(directory)) {
            walk.forEach(paths::add);
        } catch (IOException ignored) {
            return;
        }
        // 先深后浅：否则非空目录删不掉
        for (int index = paths.size() - 1; index >= 0; index--) {
            try {
                Files.deleteIfExists(paths.get(index));
            } catch (IOException ignored) {
                // 见方法注释
            }
        }
    }

    /** 自检里的一项检查体。 */
    @FunctionalInterface
    private interface Check {
        void run() throws Exception;
    }

    /** 自检失败（与 JUnit 的 AssertionError 无关：生产代码里不该依赖测试框架）。 */
    private static final class SelfTestFailure extends RuntimeException {

        private static final long serialVersionUID = 1L;

        SelfTestFailure(String message) {
            super(message);
        }
    }

    /**
     * 自检用的 SQL 执行层：<b>不连任何数据库</b>，任何语句都返回"执行失败"。
     *
     * <p>这样"SQL 失败 ⇒ 错误计数 + 退出码 1"这条路径在没有服务端的情况下也能被验证；
     * 需要真实查询的检查只在 {@code --logon} 给出时追加（见 {@link #databaseCheck}）。</p>
     */
    private static final class SelfTestSqlExecutor implements SqlExecutor {

        private boolean connected;

        private String lastError;

        @Override
        public boolean isConnected() {
            return connected;
        }

        @Override
        public void connect(Map<String, Object> ir) {
            connected = true;
            lastError = null;
        }

        @Override
        public void disconnect() {
            connected = false;
        }

        @Override
        public List<CommandOutcome> session(String action, String sessionName) {
            return List.of();
        }

        @Override
        public ResultModel execute(String statement) {
            lastError = "no database in self test: statement [" + statement
                    + "] was not executed (start dbcli with --logon to run database checks)";
            return new ResultModel(1, 0, null, List.of(), List.of(), List.of(), Map.of());
        }

        @Override
        public String lastError() {
            return lastError;
        }
    }
}
