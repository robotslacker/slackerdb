package org.slackerdb.dbcli.engine;

import org.slackerdb.common.utils.OSUtil;
import org.slackerdb.dbcli.assertion.AssertEvaluator;
import org.slackerdb.dbcli.assertion.ResultModel;
import org.slackerdb.dbcli.common.CommandOutcome;
import org.slackerdb.dbcli.compare.CompareReporter;
import org.slackerdb.dbcli.job.ProcessTree;
import org.slackerdb.dbcli.report.StatementLog;
import org.slackerdb.dbcli.script.SqlAnalyzer;
import org.slackerdb.dbcli.sql.JdbcSqlExecutor;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 脚本执行引擎：**逐行累积 → 分析 → 分派 → 输出**，一条直线。
 *
 * <h2>语句怎么被切出来（唯一的控制流判据）</h2>
 * <p>把累积缓冲交给 {@link SqlAnalyzer}；{@code isFinished=false} 表示"语句还没写完"
 * （{@code select 1} 缺 {@code ;}、{@code create procedure …} 缺行首 {@code /}、
 * {@code _echo} 缺 {@code echo off} 都是这一类，其中 {@code missing SQL_END} 是最常见的形状），
 * 于是继续读下一行；{@code isFinished=true} 才执行。脚本结束时缓冲里还有活儿 → 报
 * "Incomplete statement"（而不是静默丢掉）。</p>
 *
 * <p><b>一行多条语句</b>（{@code select 1; select 2;}）由 {@link StatementSplitter} 按顶层
 * {@code ;} 给出切分点（引号内 / 注释内 / {@code {% %}} 内的 {@code ;} 不算），
 * 本类只负责"把一段候选文本当作完整语句处理一次"；切分点的取舍与缓冲推进在
 * {@link ScriptSession} 里（批处理与控制台共用同一段状态机，因此两种跑法行为一致）。</p>
 *
 * <p>空行与以 {@code --}/{@code #} 开头的行在**缓冲为空**时被跳过（注释只在语句之外生效，
 * 语句内部的行原样喂给分析器）。</p>
 *
 * <h2>{@code --logfile}：语句级执行日志</h2>
 * <p>每条语句（含分析失败、未知命令、脚本末尾没写完的那条）都在 {@link #executeStatement} 与
 * {@link #execute} 这两处**唯一**的记录点上写一行 {@link org.slackerdb.dbcli.report.StatementLog}；
 * 序号在日志内部递增，因此批处理与控制台跑同一脚本得到同样的日志内容（耗时列可关，见
 * {@code --no-logfile-timing}）。日志是旁路产物：写不进去不改变脚本结果与退出码。</p>
 *
 * <h2>错误、{@code _WHENEVER} 与退出码（§3.7）</h2>
 * <ul>
 *   <li>错误 = 可读消息（打到 stderr）+ 错误计数 1 次；默认行为是 <b>继续</b>；</li>
 *   <li>{@code _WHENEVER ERROR EXIT n}：第一次出错就**立刻**结束整次运行并返回 {@code n}；</li>
 *   <li>{@code _WHENEVER ERROR CONTINUE}：显式回到默认行为；</li>
 *   <li>{@code _EXIT n}/{@code _QUIT n}：立刻以 {@code n} 结束；</li>
 *   <li>最终退出码由 {@link ScriptContext#finalExitCode()} 统一计算：显式退出码优先，
 *       否则"有错误 → 1"（这条同时覆盖 {@code _COMPARE} 失败 1 与断言失败），否则 0；</li>
 *   <li>未捕获异常由 {@code Main} 收敛成 255（本类内部不放任异常外溢）。</li>
 * </ul>
 *
 * <h2>{@code _COMPARE} 失败怎么算</h2>
 * <p>{@code CompareCommandDispatcher} 的契约里"比对失败"是**正常结果**（状态行
 * {@code Compare failed.}、{@code errorCode=0}，见 docs/dbcli-compare-spec.md §7）。
 * 而 §3.7 要求"{@code _COMPARE} 失败 1"，因此引擎按**冻结文案**识别该状态行并计一次错误：
 * 它不改变比对本身的输出，只影响 {@code _WHENEVER ERROR} 与退出码。</p>
 *
 * <h2>作业线程里的协作式停止（{@link StopSignal}）</h2>
 * <p>作业线程用的是带信号的构造器（见 {@code ScriptJobExecutor}）：{@code stopRequested()} 为真时，
 * 引擎在下一条语句之前抛 {@link ScriptStoppedException}，并且 {@code _SLEEP} 分段睡、{@code _HOST}
 * 分段等（停止请求一到就销毁本地子进程）。JDBC 长语句由 {@code JdbcSqlExecutor#cancelCurrentStatement()}
 * 通过作业的取消回调取消。父脚本与控制台拿的是 {@link StopSignal#NEVER}，因此以上分支对它们不生效。</p>
 */
public final class ScriptRunner {

    /** {@code _START} 的递归深度上限（防止脚本互相调用把栈撑爆）。 */
    public static final int MAX_SCRIPT_DEPTH = 16;

    /** SQL 语句的 IR {@code name} 集合（见 docs/dbcli-design.md §4.2）。 */
    private static final Set<String> SQL_STATEMENTS = Set.of(
            "SELECT", "CREATE", "INSERT", "UPDATE", "DELETE", "DROP", "REPLACE",
            "DECLARE", "BEGIN", "PROCEDURE", "COMMIT", "ROLLBACK");

    /** 分析器错误文案里的行号前缀（{@code line12:3  msg }），用于把行号还原成脚本里的绝对行。 */
    private static final Pattern LINE_PREFIX = Pattern.compile("^line(\\d+):");

    /** 没有测量耗时（分析阶段就失败、或脚本末尾没写完）时 {@code elapsedMs} 列的取值。 */
    private static final long NO_TIMING = -1L;

    /** {@code _SPOOL OFF} 里的 {@code off}：按用户本意当"停 spool"（§7.2.1 决策 2）。 */
    private static final String STOP_SPOOL_WORD = "off";

    /** 作业被停止时，{@code _SLEEP} 与 {@code _HOST} 的等待分片（毫秒）：停止请求最多晚这么久被看见。 */
    private static final long STOP_POLL_MILLIS = 50L;

    private final ScriptContext context;

    /** 协作式停止信号（作业线程用；父脚本与控制台是 {@link StopSignal#NEVER}）。 */
    private final StopSignal stopSignal;

    public ScriptRunner(ScriptContext context) {
        this(context, StopSignal.NEVER);
    }

    /**
     * @param stopSignal 停止信号：{@code stopRequested()} 为真时不再执行下一条语句，并尽快唤醒
     *                   {@code _SLEEP}/{@code _HOST}（见 {@link StopSignal}）
     */
    public ScriptRunner(ScriptContext context, StopSignal stopSignal) {
        this.context = context;
        this.stopSignal = stopSignal == null ? StopSignal.NEVER : stopSignal;
    }

    // ---------------------------------------------------------------------- 入口

    /**
     * 执行一个脚本文件。
     *
     * @param scriptFile 脚本文件
     * @param argv       {@code _START} 传进来的参数（顶层运行为空表），可用 {@code {{ARGV1}}} 取
     * @return 进程退出码（§3.7）
     */
    public int runFile(Path scriptFile, List<String> argv) {
        Path file = scriptFile == null ? null : scriptFile.toAbsolutePath().normalize();
        if (file == null || !Files.isRegularFile(file)) {
            reportError("Script file [" + scriptFile + "] does not exist.");
            return context.finalExitCode();
        }
        String text;
        try {
            text = Utf8Text.read(file);
        } catch (IOException readFailed) {
            reportError("Cannot read script file [" + file + "]: " + readFailed.getMessage());
            return context.finalExitCode();
        }
        return runScript(text, file.toString(), file, argv);
    }

    /**
     * 执行一段脚本文本（stdin 管道、{@code --logon} 的单行脚本、测试都用它）。
     *
     * @param scriptName 显示名（错误文案里用）
     */
    public int runText(String text, String scriptName, List<String> argv) {
        return runScript(text, scriptName, null, argv);
    }

    /**
     * 打开一个"逐行喂入"的会话（交互式控制台与批处理共用）。
     *
     * <p><b>嵌套深度检查不在这里</b>：{@code _START} 递归一律走 {@link #runFile}/{@link #runText}
     * （那里检查深度），控制台始终在深度 0 打开会话。</p>
     *
     * @param scriptName 显示名（错误文案里用）
     * @param scriptFile 脚本文件（{@code _START} 的相对路径回退用；控制台/stdin 为 null）
     */
    public ScriptSession openSession(String scriptName, Path scriptFile, List<String> argv) {
        return new ScriptSession(this, context, scriptName, scriptFile, argv);
    }

    private int runScript(String text, String scriptName, Path scriptFile, List<String> argv) {
        checkStopRequested();
        boolean topLevel = context.depth() == 0;
        if (context.depth() >= MAX_SCRIPT_DEPTH) {
            reportError("_START nesting is too deep (limit " + MAX_SCRIPT_DEPTH + "): ["
                    + scriptName + "]");
            return context.finalExitCode();
        }
        try (ScriptSession session = openSession(scriptName, scriptFile, argv)) {
            session.feedText(text);
            session.finish();
        }
        return topLevel ? context.finalExitCode() : context.exitCode();
    }

    // ---------------------------------------------------------------- 语句累积/分派

    /**
     * 把一段候选文本当作**一条**语句处理：变量替换 → 分析 → 执行（或报错），并写执行日志。
     *
     * <p>这是"语句 → 结果"的唯一入口，也是 {@link ScriptSession} 判断"前缀是否可消费"的判据。</p>
     *
     * @param rawCandidate 候选语句原文（可能只是累积缓冲的前缀）
     * @param startLine    候选语句第一行在脚本里的绝对行号（分析器文案是相对行号，这里换算）
     * @return {@code true} 表示这条候选**已定性**（已执行或已报错，调用方可从缓冲消费掉）；
     *         {@code false} 表示"还没写完"，调用方应继续累积或尝试更长的前缀
     */
    boolean executeStatement(String rawCandidate, int startLine) {
        // 作业被请求停止（_JOB ABORT/SHUTDOWN/管理器关闭）时，下一条语句不再执行：让作业线程尽快收尾
        checkStopRequested();
        String resolved;
        try {
            resolved = context.variables().resolve(rawCandidate);
        } catch (VariableExpressionException variableError) {
            // 替换目标非法（含表达式/函数调用）：该语句不执行，按错误语句处理（决策 3）
            logStatement(typeOf(rawCandidate, null), rawCandidate, false, 1, NO_TIMING);
            reportError(variableError.getMessage());
            return true;
        }
        SqlAnalyzer.Result result = SqlAnalyzer.analyze(resolved);
        if (!result.isFinished()) {
            // 语句还没写完（缺 ';' / 缺行首 '/' / _echo 缺 echo off…）：继续读下一行
            return false;
        }
        Map<String, Object> ir = result.parsedObject();
        if (ir == null) {
            logStatement(typeOf(resolved, null), resolved, false, errorCodeOf(result.errorCode()), NO_TIMING);
            reportUnparsable(resolved, result.errorMsg(), startLine);
            return true;
        }
        if (result.errorCode() != 0 && !isStopSpoolQuirk(ir)) {
            logStatement(typeOf(resolved, ir), resolved, false, result.errorCode(), NO_TIMING);
            reportError(absoluteLineMessage(result.errorMsg(), startLine));
            return true;
        }
        execute(ir, resolved);
        return true;
    }

    /**
     * {@code _spool} 不带参数时，语法要求 {@code SPOOL_OFF|SPOOL_EXPRESSION} 必填，
     * ANTLR 的错误恢复仍然给出 {@code {name=SPOOL, file=""}} 且 {@code errorCode=1}。
     * 这是"停 spool"的写法之一，因此对这个形状放行；其余 {@code errorCode != 0} 一律当语法错误。
     */
    private static boolean isStopSpoolQuirk(Map<String, Object> ir) {
        return "SPOOL".equals(ir.get("name"))
                && (ir.get("file") == null || String.valueOf(ir.get("file")).isEmpty());
    }

    /** 连 IR 都没有：要么是未知命令（{@code _XXX}），要么是语法上不成句的输入。 */
    private void reportUnparsable(String text, String errorMsg, int bufferStartLine) {
        String firstWord = firstWord(text);
        if (firstWord != null && firstWord.startsWith("_")) {
            reportError("Unknown command [" + firstWord + "]. Run _HELP for the command list.");
            return;
        }
        reportError(absoluteLineMessage(errorMsg, bufferStartLine));
    }

    /** 输入结束时缓冲里还有没写完的语句：如实报错，并在执行日志里留一条 ERROR。 */
    void reportIncomplete(String raw, int bufferStartLine) {
        logStatement(typeOf(raw, null), raw, false, 1, NO_TIMING);
        String errorMsg;
        try {
            errorMsg = SqlAnalyzer.analyze(context.variables().resolve(raw)).errorMsg();
        } catch (VariableExpressionException variableError) {
            reportError(variableError.getMessage());
            return;
        }
        String detail = errorMsg == null || errorMsg.isBlank()
                ? "the statement is not terminated" : absoluteLineMessage(errorMsg, bufferStartLine);
        reportError("Incomplete statement at the end of script [" + context.currentScriptName()
                + "]: " + detail);
    }

    /**
     * 按 IR 的 {@code name} 分派（SQL 语句 → 执行层；命令 → 本引擎或既有分派器），并写执行日志。
     *
     * @param commandText 实际执行的命令原文（日志的 {@code text} 列；变量已替换）
     */
    private void execute(Map<String, Object> ir, String commandText) {
        String name = ir.get("name") == null ? "" : String.valueOf(ir.get("name")).toUpperCase(Locale.ROOT);
        long startedAt = System.nanoTime();
        int errorsBefore = context.errorCount();
        if (SQL_STATEMENTS.contains(name)) {
            executeSql(ir);
        } else if (CommandDispatcher.supports(name)) {
            dispatch(ir);
        } else {
            switch (name) {
                case "ASSERT" -> runAssert(ir);
                case "SET" -> runSet(ir);
                case "SPOOL" -> runSpool(ir);
                case "ECHO" -> runEcho(ir);
                case "START" -> runStart(ir);
                case "WHENEVER" -> runWhenever(ir);
                case "SLEEP" -> runSleep(ir);
                case "HOST" -> runHost(ir);
                case "LOAD" -> runLoad(ir);
                case "USE" -> runUse(ir);
                case "HELP" -> runHelp(ir);
                case "EXIT", "QUIT" -> runExit(ir);
                default -> reportError("Unknown command [" + name + "]. Run _HELP for the command list.");
            }
        }
        long elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L;
        // 状态判据是"错误计数有没有涨"：这一条同时覆盖 SQL 失败、断言失败、_COMPARE 失败与分派器错误
        logStatement(typeOf(commandText, ir), commandText,
                context.errorCount() == errorsBefore, 1, elapsedMillis);
    }

    // ------------------------------------------------------------------ 执行日志

    /**
     * 记一条语句到 {@code --logfile}。
     *
     * @param ok         成功（{@code errorCode} 列写 0）或失败（写传入的 {@code errorCode}）
     * @param errorCode  失败时的错误码：分析器给的 1/-1，或引擎侧的 1
     */
    private void logStatement(String type, String text, boolean ok, int errorCode, long elapsedMillis) {
        context.statementLog().record(type, text,
                ok ? StatementLog.OK : StatementLog.ERROR,
                ok ? 0 : errorCodeOf(errorCode),
                elapsedMillis);
    }

    /** 失败记录的错误码：0 收敛成 1（不出现"错误码 0 的错误"）；分析器的 -1 原样保留。 */
    private static int errorCodeOf(int errorCode) {
        return errorCode == 0 ? 1 : errorCode;
    }

    /** 日志的 {@code type} 列：有 IR 用 IR 的 {@code name}，否则取原文第一个词的大写形式。 */
    private static String typeOf(String text, Map<String, Object> ir) {
        if (ir != null && ir.get("name") != null) {
            return String.valueOf(ir.get("name")).toUpperCase(Locale.ROOT);
        }
        String firstWord = firstWord(text);
        return firstWord == null ? "-" : firstWord.toUpperCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------- SQL 语句

    private void executeSql(Map<String, Object> ir) {
        String statement = ir.get("statement") == null ? "" : String.valueOf(ir.get("statement"));
        ResultModel model = context.sqlExecutor().execute(statement);
        context.setLastResult(model);
        if (model.errorCode() != 0) {
            reportError(context.sqlExecutor().lastError());
            return;
        }
        if (!model.headers().isEmpty()) {
            context.output().printTable(model.headers(), model.columnTypes(), model.rows());
        }
        if (context.feedbackOn()) {
            context.output().printStatus(model.status());
        }
    }

    // ------------------------------------------------------------------ 既有分派器

    private void dispatch(Map<String, Object> ir) {
        for (CommandOutcome outcome : context.dispatcher().dispatch(ir)) {
            if (outcome instanceof CommandOutcome.Status status) {
                if (status.text() != null) {
                    context.output().printStatus(status.text());
                    if (CompareReporter.STATUS_FAILED.equals(status.text())) {
                        // 见类注释：比对失败是"正常结果"，但按 §3.7 要影响退出码与 _WHENEVER
                        reportError(status.text());
                    }
                }
            } else if (outcome instanceof CommandOutcome.Table table) {
                // 分派器的表格没有列类型信息（CommandOutcome 里没有这个字段）：按字符串全左对齐渲染
                context.output().printTable(table.headers(), null, table.rows());
            } else if (outcome instanceof CommandOutcome.Error error) {
                reportError(error.message());
            }
        }
    }

    // --------------------------------------------------------------------- ASSERT

    private void runAssert(Map<String, Object> ir) {
        String expression = ir.get("expression") == null ? "" : String.valueOf(ir.get("expression"));
        String assertName = ir.get("assertName") == null ? null : String.valueOf(ir.get("assertName"));
        AssertEvaluator.Verdict verdict = AssertEvaluator.evaluate(expression, context.assertModel(),
                assertName);
        // 状态文案是输出契约（§3.4.2）：先用状态行打到 stdout，失败时再按错误语句处理（§7.2 第 3 条）
        context.output().printStatus(verdict.status());
        if (!verdict.passed()) {
            reportError(verdict.status());
        }
    }

    // ------------------------------------------------------------------------ SET

    private void runSet(Map<String, Object> ir) {
        Object rawOptionName = ir.get("optionName");
        if (rawOptionName == null) {
            printSetTable();
            return;
        }
        String optionName = String.valueOf(rawOptionName);
        Object rawOptionValue = ir.get("optionValue");
        if (optionName.startsWith("@")) {
            String variableName = optionName.substring(1);
            if (variableName.isEmpty()) {
                reportError("Variable name is missing for _SET.");
                return;
            }
            if (rawOptionValue == null) {
                reportError("Missing value for variable [" + variableName + "].");
                return;
            }
            context.variables().setVariable(variableName, String.valueOf(rawOptionValue));
            return;
        }
        if (!context.isKnownOption(optionName)) {
            reportError("Unknown set option [" + optionName + "].");
            return;
        }
        String value = rawOptionValue == null ? "" : String.valueOf(rawOptionValue).strip();
        if (!"on".equalsIgnoreCase(value) && !"off".equalsIgnoreCase(value)) {
            reportError("Set option [" + optionName.toLowerCase(Locale.ROOT)
                    + "] requires ON or OFF" + (value.isEmpty() ? "." : ", got [" + value + "]."));
            return;
        }
        context.setOption(optionName, value);
        if ("autocommit".equals(optionName.toLowerCase(Locale.ROOT))) {
            try {
                context.sqlExecutor().setAutoCommit("on".equalsIgnoreCase(value));
            } catch (RuntimeException autoCommitFailed) {
                reportError(messageOf(autoCommitFailed));
            }
        }
    }

    private void printSetTable() {
        context.output().printStatus("Current set options:");
        List<List<Object>> rows = new ArrayList<>();
        for (String option : context.optionOrder()) {
            rows.add(List.of(option, String.valueOf(context.option(option)), context.optionDefault(option)));
        }
        context.output().printTable(List.of("Option", "Current value", "Default value"), null, rows);
    }

    // ---------------------------------------------------------------------- SPOOL

    /**
     * {@code _SPOOL <file>} 开始 tee；{@code _SPOOL}（无参）或 {@code _SPOOL OFF} 停止 tee。
     *
     * <p><b>{@code _SPOOL OFF} 的语义（§7.2.1 决策 2）</b>：词法命中顺序让 {@code off} 落在
     * {@code SPOOL_EXPRESSION} 上（IR 里是 {@code file='off'}，见 §4.2 第 9 条），
     * 但按用户本意它就是"停 spool"，因此这里对 {@code off}（大小写无关）走停止分支。
     * 代价是<b>没法把 {@code off} 当作名字</b>——要真的输出到名为 {@code off} 的文件，
     * 写路径即可（{@code _spool ./off} 或绝对路径），IR 的 {@code file} 就不再等于 {@code off}。</p>
     */
    private void runSpool(Map<String, Object> ir) {
        Object rawFile = ir.get("file");
        String file = rawFile == null ? "" : String.valueOf(rawFile).strip();
        if (file.isEmpty() || STOP_SPOOL_WORD.equalsIgnoreCase(file)) {
            if (context.output().isSpooling()) {
                // 先打状态再关文件：这样 spool 文件里两种标记（started/stopped）都在
                context.output().printStatus("Spool stopped.");
                context.output().stopSpool();
            } else {
                context.output().printStatus("Spool is not active.");
            }
            return;
        }
        Path target = resolvePath(file);
        try {
            context.output().startSpool(target);
            context.output().printStatus("Spool started [" + target + "].");
        } catch (IOException spoolFailed) {
            reportError("Cannot open spool file [" + target + "]: " + spoolFailed.getMessage());
        }
    }

    // ----------------------------------------------------------------------- ECHO

    private void runEcho(Map<String, Object> ir) {
        // `_ECHO <题头>` + 若干行正文 + `echo off`：**正文（block）**就是数据行；
        // `_ECHO` 行上的文字（IR 里的 param）只当标题用，不参与输出
        String block = ir.get("block") == null ? "" : String.valueOf(ir.get("block"));
        if (block.isEmpty()) {
            return;
        }
        for (String line : block.split("\n", -1)) {
            context.output().printData(line);
        }
    }

    // ---------------------------------------------------------------------- START

    private void runStart(Map<String, Object> ir) {
        Object rawScript = ir.get("script");
        if (rawScript == null || String.valueOf(rawScript).isBlank()) {
            reportError("Missing script name for _START.");
            return;
        }
        String script = String.valueOf(rawScript);
        if (context.depth() >= MAX_SCRIPT_DEPTH) {
            reportError("_START nesting is too deep (limit " + MAX_SCRIPT_DEPTH + "): [" + script + "]");
            return;
        }
        Path file = resolveScriptFile(script);
        if (file == null) {
            reportError("Script file [" + script + "] does not exist.");
            return;
        }
        List<String> childArgv = new ArrayList<>();
        if (ir.get("argv") instanceof List<?> argv) {
            for (Object argument : argv) {
                childArgv.add(String.valueOf(argument));
            }
        }
        runFile(file, childArgv);
    }

    /** 子脚本定位：先按工作目录，再按当前脚本所在目录（子脚本常与父脚本放一起）。 */
    private Path resolveScriptFile(String script) {
        Path candidate = resolvePath(script);
        if (Files.isRegularFile(candidate)) {
            return candidate;
        }
        Path current = context.currentScriptFile();
        if (current != null && current.getParent() != null) {
            Path beside = current.getParent().resolve(script).normalize();
            if (Files.isRegularFile(beside)) {
                return beside;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------- WHENEVER

    private void runWhenever(Map<String, Object> ir) {
        String condition = ir.get("condition") == null ? "error" : String.valueOf(ir.get("condition"));
        String action = ir.get("action") == null ? "continue" : String.valueOf(ir.get("action"));
        int exitCode = ir.get("exitCode") instanceof Integer value ? value : 0;
        context.setWhenever(new ScriptContext.Whenever(condition, action, exitCode));
    }

    // ---------------------------------------------------------------------- SLEEP

    private void runSleep(Map<String, Object> ir) {
        String text = ir.get("sleepTime") == null ? "" : String.valueOf(ir.get("sleepTime")).strip();
        double seconds;
        try {
            seconds = Double.parseDouble(text);
        } catch (NumberFormatException invalidSleep) {
            reportError("Invalid sleep time [" + text + "].");
            return;
        }
        if (seconds < 0) {
            reportError("Invalid sleep time [" + text + "].");
            return;
        }
        try {
            sleepInterruptibly(seconds);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            reportError("Sleep interrupted.");
            return;
        }
        // 停止请求（优雅 shutdown 不中断线程，只置位）：不必睡满，立刻交给上层收尾
        checkStopRequested();
    }

    /**
     * 可中断、且能看见停止请求的等待。
     *
     * <p>分段睡（{@link #STOP_POLL_MILLIS}）有两个好处：{@code shutdown} 的优雅期不必等睡眠结束，
     * 而且 {@code Thread.sleep} 本来就是可中断的，{@code abort} 的 {@code interrupt()} 一样能立刻唤醒它。
     * 总时长仍然逼近请求值（每段按剩余时间睡，不为轮询额外加班）。</p>
     */
    private void sleepInterruptibly(double seconds) throws InterruptedException {
        long deadline = System.nanoTime() + (long) (seconds * 1_000_000_000d);
        while (true) {
            long remainingNanos = deadline - System.nanoTime();
            if (remainingNanos <= 0 || stopSignal.stopRequested()) {
                return;
            }
            long sliceMillis = Math.min(remainingNanos / 1_000_000L + 1L, STOP_POLL_MILLIS);
            Thread.sleep(sliceMillis);
        }
    }

    // ----------------------------------------------------------------------- HOST

    private void runHost(Map<String, Object> ir) {
        String script = ir.get("script") == null ? "" : String.valueOf(ir.get("script"));
        if (script.isBlank()) {
            reportError("Missing command for _HOST.");
            return;
        }
        // 多行 `_HOST` 的 IR 里已经是 " & " 分隔（见 SqlIrVisitor.visitHost），按它拆开顺序执行
        for (String command : script.split(" & ")) {
            String single = command.strip();
            if (single.isEmpty()) {
                continue;
            }
            Integer exitCode = runHostCommand(single);
            if (exitCode == null) {
                return;
            }
            if (exitCode != 0) {
                reportError("Command [" + single + "] finished with exit code [" + exitCode + "].");
            }
            if (context.exitRequested()) {
                return;
            }
        }
    }

    /**
     * 跑一条本地命令：stdout 逐行当数据、stderr 逐行当错误输出（两者**不交织**，与 {@code _SSH EXECUTE}
     * 的已知差异同源）；退出码非 0 由调用方计一次错误。
     *
     * <p><b>可中断</b>：两侧输出都由 daemon 抽水线程读走（管道写满会把子进程和我们一起卡死），
     * 主流程只阻塞在**可中断**的 {@code waitFor}/{@code get} 上；停止请求一到（或线程被
     * {@code interrupt()}）就销毁本地子进程并如实报告，绝不留孤儿进程。</p>
     *
     * @return 退出码；启动/等待失败或中途被停掉返回 null（错误已报）
     */
    private Integer runHostCommand(String command) {
        List<String> argv = OSUtil.isWindows()
                ? List.of("cmd.exe", "/c", command)
                : List.of("/bin/sh", "-c", command);
        ProcessBuilder builder = new ProcessBuilder(argv);
        builder.directory(context.workingDirectory().toFile());
        builder.redirectErrorStream(false);
        Process process = null;
        try {
            process = builder.start();
            CompletableFuture<List<String>> stdoutLines = pump(process.getInputStream(), "dbcli-host-stdout");
            CompletableFuture<List<String>> stderrLines = pump(process.getErrorStream(), "dbcli-host-stderr");
            while (!process.waitFor(STOP_POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                if (stopSignal.stopRequested()) {
                    destroyProcess(process);
                    reportError("Host command stopped [" + command + "].");
                    return null;
                }
            }
            int exitCode = process.exitValue();
            for (String line : stdoutLines.get(30, TimeUnit.SECONDS)) {
                context.output().printData(line);
            }
            for (String line : stderrLines.get(30, TimeUnit.SECONDS)) {
                context.output().printError(line);
            }
            return exitCode;
        } catch (IOException startFailed) {
            reportError("Cannot run host command [" + command + "]: " + startFailed.getMessage());
            return null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            destroyProcess(process);
            reportError("Host command interrupted [" + command + "].");
            return null;
        } catch (Exception pumpFailed) {
            destroyProcess(process);
            reportError("Host command failed [" + command + "]: " + messageOf(pumpFailed));
            return null;
        }
    }

    /** 起一条 daemon 抽水线程读走一路输出（线程名固定，便于线程卫生排查）。 */
    private static CompletableFuture<List<String>> pump(InputStream stream, String threadName) {
        CompletableFuture<List<String>> lines = new CompletableFuture<>();
        Thread pump = new Thread(() -> lines.complete(readLines(stream)), threadName);
        pump.setDaemon(true);
        pump.start();
        return lines;
    }

    /**
     * 销毁本地子进程**及其整棵进程树**（先优雅，再强杀），失败不报错：调用方已经在收尾，
     * 报错只会盖住真正的原因。
     *
     * <p>实现在 {@link ProcessTree}（与 {@code mode=process} 的作业进程共用同一份逻辑）：
     * {@code Process.destroy()} 只杀直接子进程，Windows 上 {@code _HOST} 的 {@code cmd.exe} 被杀之后
     * 命令真正的进程会变成**孤儿继续运行**，并攥住"以脚本工作目录为句柄"的目录（见 §5 第 18 条）。</p>
     */
    private static void destroyProcess(Process process) {
        ProcessTree.destroy(process, STOP_POLL_MILLIS);
    }

    /**
     * 读子进程的一路输出。
     *
     * <p>解码用 **JVM 默认字符集**：本地命令按平台编码输出（中文 Windows 的 {@code cmd.exe} 是 GBK），
     * 硬按 UTF-8 解会把中文命令输出变成乱码；这与"脚本/期望文件只支持 UTF-8"（决策 19）不冲突，
     * 后者管的是我们读写的文件。</p>
     */
    private static List<String> readLines(InputStream stream) {
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(stream, Charset.defaultCharset()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
            }
        } catch (IOException readFailed) {
            // 进程输出读不完时保留已读到的行（异常不冒出去）
        }
        return lines;
    }

    // ----------------------------------------------------------------------- LOAD

    private void runLoad(Map<String, Object> ir) {
        String option = ir.get("option") == null ? "" : String.valueOf(ir.get("option")).toUpperCase(Locale.ROOT);
        switch (option) {
            case "MAP" -> loadMap(ir);
            case "JDBCDRIVER" -> loadJdbcDriver(ir);
            default -> reportError("Unsupported load option [" + ir.get("option") + "].");
        }
    }

    private void loadMap(Map<String, Object> ir) {
        Object rawFile = ir.get("mapFile");
        if (rawFile == null || String.valueOf(rawFile).isBlank()) {
            reportError("Missing map file for _LOAD MAP.");
            return;
        }
        Path file = resolvePath(String.valueOf(rawFile));
        try {
            context.variables().addCommandMapFile(file);
            context.output().printStatus("Mappings loaded from [" + file + "].");
        } catch (VariableExpressionException mapFailed) {
            reportError(mapFailed.getMessage());
        }
    }

    /**
     * {@code _LOAD JDBCDRIVER}：**只支持项目自带的 SlackerDB 驱动**（决策 1）。
     *
     * <p>本命令因此不做任何动态加驱动的事：认得出自带驱动就报"已加载"，其它一律给明确错误。</p>
     */
    private void loadJdbcDriver(Map<String, Object> ir) {
        String driverClass = unquote(ir.get("driverClass") == null ? null : String.valueOf(ir.get("driverClass")));
        boolean hasOtherKeys = ir.get("driverFile") != null || ir.get("driverURL") != null
                || ir.get("driverName") != null || ir.get("driverProps") != null;
        if (driverClass == null || driverClass.isBlank()) {
            if (!hasOtherKeys) {
                context.output().printStatus("Driver [" + JdbcSqlExecutor.BUNDLED_DRIVER_CLASS + "] loaded.");
            } else {
                reportError("LOAD JDBCDRIVER requires CLASS=<driver class>.");
            }
            return;
        }
        if (JdbcSqlExecutor.BUNDLED_DRIVER_CLASS.equalsIgnoreCase(driverClass)) {
            context.output().printStatus("Driver [" + JdbcSqlExecutor.BUNDLED_DRIVER_CLASS + "] loaded.");
            return;
        }
        reportError("Unsupported JDBC driver [" + driverClass
                + "]: dbcli only supports the bundled SlackerDB driver (decision 1).");
    }

    // ------------------------------------------------------------------ USE / HELP

    private void runUse(Map<String, Object> ir) {
        String nameSpace = ir.get("nameSpace") == null ? "SQL" : String.valueOf(ir.get("nameSpace"));
        context.output().printStatus("Namespace [" + nameSpace + "] selected.");
    }

    private void runHelp(Map<String, Object> ir) {
        String topic = ir.get("topic") == null ? "" : String.valueOf(ir.get("topic")).strip();
        if (topic.isEmpty()) {
            for (String line : HELP_OVERVIEW) {
                context.output().printData(line);
            }
            return;
        }
        List<String> detail = HELP_TOPICS.get(topic.toUpperCase(Locale.ROOT));
        if (detail == null) {
            reportError("Unknown help topic [" + topic + "].");
            return;
        }
        for (String line : detail) {
            context.output().printData(line);
        }
    }

    // ------------------------------------------------------------------ EXIT / QUIT

    private void runExit(Map<String, Object> ir) {
        int exitValue = ir.get("exitValue") instanceof Integer value ? value : 0;
        context.requestExit(exitValue);
    }

    // ------------------------------------------------------------------ 错误与工具

    /**
     * 协作式停止的唯一判据点：被请求停止就抛 {@link ScriptStoppedException}，由作业侧收尾。
     *
     * <p>父脚本与控制台的信号是 {@link StopSignal#NEVER}，因此这条判断对它们恒为假——执行路径不变。</p>
     */
    private void checkStopRequested() {
        if (stopSignal.stopRequested()) {
            throw new ScriptStoppedException();
        }
    }

    /** 报一次错误：stderr + 错误计数 + {@code _WHENEVER ERROR} 判定。 */
    private void reportError(String message) {
        context.output().printError(message == null || message.isBlank() ? "ERROR: unknown failure." : message);
        context.countError();
        ScriptContext.Whenever whenever = context.whenever();
        if ("exit".equalsIgnoreCase(whenever.action())) {
            context.requestExit(whenever.exitCode());
        }
    }

    /** 相对路径基准是**注入的工作目录**（不是进程当前目录）。 */
    private Path resolvePath(String name) {
        Path path = Path.of(name);
        return path.isAbsolute() ? path.normalize() : context.workingDirectory().resolve(path).normalize();
    }

    /** 分析器文案里的行号是"相对累积缓冲"的，这里换算成脚本里的绝对行号。 */
    private static String absoluteLineMessage(String message, int bufferStartLine) {
        if (message == null || bufferStartLine <= 1) {
            return message;
        }
        Matcher matcher = LINE_PREFIX.matcher(message);
        if (!matcher.find()) {
            return message;
        }
        int line = Integer.parseInt(matcher.group(1)) + bufferStartLine - 1;
        return "line" + line + ":" + message.substring(matcher.end());
    }

    private static String firstWord(String text) {
        String stripped = text.strip();
        int end = 0;
        while (end < stripped.length() && !Character.isWhitespace(stripped.charAt(end))) {
            end++;
        }
        return end == 0 ? null : stripped.substring(0, end);
    }

    private static String unquote(String value) {
        if (value == null || value.length() < 2) {
            return value;
        }
        char first = value.charAt(0);
        char last = value.charAt(value.length() - 1);
        if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static String messageOf(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }

    // ------------------------------------------------------------------- _HELP 文本

    private static final List<String> HELP_OVERVIEW = List.of(
            "Available commands:",
            "  <SQL statement>              SELECT/INSERT/UPDATE/DELETE/CREATE/DROP/REPLACE/DECLARE/BEGIN/",
            "                               PROCEDURE/COMMIT/ROLLBACK; end with ';' (or a line with '/' for blocks)",
            "                               several statements may share one line: 'select 1; select 2;'",
            "  _ASSERT <l> <op> <r> [, n]   evaluate an assertion against the last SQL result",
            "  _COMPARE <work> <ref>        compare two files (see _HELP COMPARE)",
            "  _CONNECT <url> | /mem        open a connection (jdbc:slackerdb://host:port/service)",
            "  _DISCONNECT                  close the current connection",
            "  _ECHO ... echo off           echo the following lines as data",
            "  _EXIT [n] | _QUIT [n]        stop the script with exit code n",
            "  _HELP [topic]                this list, or details for one command",
            "  _HOST <command>              run a local command, stdout/stderr line by line",
            "  _JOB ...                     concurrent job threads (see _HELP JOB)",
            "  _LOAD MAP <file>             load map rules; _LOAD JDBCDRIVER CLASS=... loads the bundled driver",
            "  _SESSION SAVE|RESTORE|RELEASE|SAVEURL|SHOW <name>",
            "  _SET @name <value>           set a script variable",
            "  _SET FEEDBACK ON|OFF         print (or not) the 'N rows selected.' status line",
            "  _SET AUTOCOMMIT ON|OFF       switch JDBC autocommit",
            "  _SLEEP <seconds>             sleep",
            "  _SPOOL <file> | _SPOOL       start a tee to <file> / stop it (also: _SPOOL OFF)",
            "  _SSH ...                     remote SSH/SFTP (see _HELP SSH)",
            "  _START <script> [args...]    run a child script; args are {{ARGV1}}, {{ARGV2}}…",
            "  _USE SQL                     select the namespace (only SQL exists)",
            "  _WHENEVER ERROR CONTINUE|EXIT <n>",
            "Variables: {{name}} or ${name}; sources = _SET @name, --var, {{ARGVn}}, map rules, environment.");

    private static final Map<String, List<String>> HELP_TOPICS = buildHelpTopics();

    private static Map<String, List<String>> buildHelpTopics() {
        Map<String, List<String>> topics = new LinkedHashMap<>();
        topics.put("ASSERT", List.of(
                "_ASSERT <selector|literal> <comparator> <literal> [, <name>]",
                "  selectors: RESULT.ERRORCODE / RESULT.ROWCOUNT / RESULT.STATUS / RESULT.ROWS.COUNT",
                "             RESULT.HEADERS[i] / RESULT.COLUMNS[i] / RESULT.ROWS[r][c] (0-based)",
                "             VAR.<name> / ENV.<name> / RUN.EXITCODE",
                "  comparators: = == <> != > >= < <= CONTAINS NOTCONTAINS MATCHES EXISTS",
                "  a failing assert counts as an error (so _WHENEVER ERROR applies)."));
        topics.put("COMPARE", List.of(
                "_COMPARE <workFile> <refFile> [MASK|CASE|IGBLANK|TRIM ...]",
                "_COMPARE SET|RESET|SKIPLINE|NOSKIPLINE|MASKLINE|NOMASKLINE ...",
                "  a difference is reported as 'Compare failed.' and makes the script exit code 1."));
        topics.put("CONNECT", List.of(
                "_CONNECT jdbc:slackerdb://host:port/service[?...]",
                "_CONNECT user/pass@jdbc:slackerdb://host:port/service",
                "_CONNECT /mem                (memory database over a Unix domain socket; Linux/macOS only)"));
        topics.put("ECHO", List.of(
                "_ECHO <title>",
                "  <lines to echo>",
                "  echo off",
                "  the lines between _ECHO and 'echo off' are printed as data (variables are resolved)."));
        topics.put("HOST", List.of(
                "_HOST <command>",
                "  runs the command through cmd.exe /c (Windows) or /bin/sh -c (elsewhere);",
                "  stdout goes to stdout line by line, stderr to stderr; a non-zero exit code is an error."));
        topics.put("JOB", List.of(
                "_JOB JOBMANAGER ON|OFF",
                "  start/stop accepting new jobs (jobs that are already running are not touched);",
                "_JOB CREATE <name> script=<file> [k=v...]",
                "  define a job: a script plus the variables its script can read (${k} / {{k}});",
                "  logon/profile/commandmap/logfile/reference are run options, not variables;",
                "_JOB SET <name> k=v...       redefine a job that is not running",
                "_JOB START <name>            run it on its own daemon thread",
                "_JOB WAIT <name> [timeout=s] wait for a job, or for a timer point (JOB:/TIMER: prefix)",
                "_JOB SHOW <name>             state / thread / elapsed / exitCode",
                "_JOB ABORT <name>            stop it now (request + interrupt)",
                "_JOB SHUTDOWN <name>         stop it gracefully (request, then interrupt after the grace)",
                "_JOB TIMER <point>           release a timer point: one barrier shared by every job",
                "  every job writes its own <name>.out / <name>.err, and all jobs share one job manager,",
                "  so a parent script and jobs at any depth can wait for each other:",
                "  _JOB WAIT TIMER:<point> in the job, _JOB TIMER <point> in the parent."));
        topics.put("LOAD", List.of(
                "_LOAD MAP <file>              load '#.<regex>:' … '#.' map rules",
                "_LOAD JDBCDRIVER CLASS=<class>  only " + JdbcSqlExecutor.BUNDLED_DRIVER_CLASS
                        + " is supported."));
        topics.put("SESSION", List.of(
                "_SESSION SAVE|RESTORE|RELEASE|SAVEURL|SHOW <name>",
                "  names are references to sessions: SAVE attaches a name, RESTORE switches to it,",
                "  SAVEURL stores only the URL (RESTORE reconnects), SHOW lists them."));
        topics.put("SET", List.of(
                "_SET                         print the option table",
                "_SET @name <value>           set a script variable ({{name}} / ${name})",
                "_SET FEEDBACK ON|OFF         print the SQL status line",
                "_SET AUTOCOMMIT ON|OFF       switch JDBC autocommit"));
        topics.put("SPOOL", List.of(
                "_SPOOL <file>                tee data and status lines to <file>",
                "_SPOOL                       stop the tee",
                "_SPOOL OFF                   stop the tee as well (decision 2: 'off' means stop, not a file)",
                "  to tee into a file whose name is really off, write a path: _SPOOL ./off"));
        topics.put("START", List.of(
                "_START <script> [args...]",
                "  runs the child script (relative to the working directory, then to the current script);",
                "  args are visible as {{ARGV1}}, {{ARGV2}}…; nesting is limited to "
                        + MAX_SCRIPT_DEPTH + " levels."));
        topics.put("WHENEVER", List.of(
                "_WHENEVER ERROR CONTINUE     keep going after an error (default)",
                "_WHENEVER ERROR EXIT <n>     stop right away with exit code <n>",
                "  without an explicit exit, a script that had errors exits with 1."));
        topics.put("JDBCDRIVER", List.of(
                "_LOAD JDBCDRIVER CLASS=" + JdbcSqlExecutor.BUNDLED_DRIVER_CLASS,
                "  dbcli only supports the bundled SlackerDB driver (decision 1)."));
        return Map.copyOf(topics);
    }
}
