package org.slackerdb.dbcli.engine;

import org.slackerdb.dbcli.assertion.ResultModel;
import org.slackerdb.dbcli.report.StatementLog;
import org.slackerdb.dbcli.sql.SqlExecutor;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 脚本执行的会话状态：一次运行中最容易被"跨语句"使用的那些东西都集中在这里。
 *
 * <p>为什么需要一个显式的上下文对象：脚本的执行是**线性推进**的，很多状态天然跨语句
 * （变量表、{@code _SET} 选项、{@code _WHENEVER} 设置、spool 目标、上一条 SQL 的
 * {@link ResultModel}、退出码、子脚本栈）。把它们塞进 {@code ScriptRunner} 的字段会让
 * "一次运行"无法与"下一次运行"分开；集中到本类之后，{@link ScriptRunner} 只负责推进，
 * {@code _START} 递归也共享同一份会话状态（与 `_EXIT` 必须是"进程级退出"这一点一致）。</p>
 *
 * <h2>几条状态纪律</h2>
 * <ul>
 *   <li>{@link #lastResult()} 只在 SQL 语句执行后更新：{@code _ASSERT} 取的就是"最近一条 SQL 的结果"
 *       （断言自身不改变它）；</li>
 *   <li>{@link #requestExit(int)} 一旦调用，整次运行立刻收尾（{@code _EXIT}/{@code _QUIT}/
 *       {@code _WHENEVER ERROR EXIT n}），且**显式退出码优先于错误计数**；</li>
 *   <li>{@link #finalExitCode()} 是"进程退出码"的唯一计算点（§3.7）：显式退出码 →
 *       有错误则 1（覆盖 {@code _COMPARE} 失败 1 与断言失败）→ 否则 0。</li>
 * </ul>
 */
public final class ScriptContext implements AutoCloseable {

    /** 选项表的固定打印顺序（{@code _SET} 无参时用）。 */
    private static final List<String> OPTION_ORDER = List.of("feedback", "autocommit");

    /** 选项默认值（{@code _SET} 表的 "Default value" 列）。 */
    private static final Map<String, String> OPTION_DEFAULTS = Map.of(
            "feedback", "on",
            "autocommit", "on");

    /**
     * {@code _WHENEVER ERROR CONTINUE|EXIT n} 的设置。
     *
     * @param condition IR 的 {@code condition}（当前只有 {@code error}）
     * @param action    {@code continue} / {@code exit}
     * @param exitCode  {@code exit} 时使用的退出码
     */
    public record Whenever(String condition, String action, int exitCode) {

        /** 默认行为：错误计数后继续（{@code _WHENEVER ERROR EXIT n} 才会中断）。 */
        public static Whenever continueOnError() {
            return new Whenever("error", "continue", 0);
        }
    }

    private final SqlExecutor sqlExecutor;
    private final ScriptOutput output;
    private final VariableResolver variables;
    private final Path workingDirectory;
    private final CommandDispatcher dispatcher;

    /** 语句级执行日志（{@code --logfile}）；没有该选项时是"什么都不记"的实现。 */
    private final StatementLog statementLog;

    private final Map<String, String> options = new LinkedHashMap<>(OPTION_DEFAULTS);

    /** 正在执行的脚本文件栈（用于错误文案与 {@code _START} 的相对路径回退；stdin 模式下元素为 null）。 */
    private final List<Path> scriptFiles = new ArrayList<>();

    /** 正在执行的脚本名栈（stdin 之类没有文件时用显示名）。 */
    private final List<String> scriptNames = new ArrayList<>();

    private Whenever whenever = Whenever.continueOnError();

    private ResultModel lastResult = ResultModel.empty();

    private int errorCount;

    private int exitCode;

    private boolean exitRequested;

    public ScriptContext(SqlExecutor sqlExecutor, ScriptOutput output, VariableResolver variables,
                         Path workingDirectory) {
        this(sqlExecutor, output, variables, workingDirectory, StatementLog.disabled());
    }

    /**
     * @param statementLog 语句级执行日志（{@code --logfile}）；<b>所有权交给本上下文</b>，
     *                     {@link #close()} 会关闭它
     */
    public ScriptContext(SqlExecutor sqlExecutor, ScriptOutput output, VariableResolver variables,
                         Path workingDirectory, StatementLog statementLog) {
        this(sqlExecutor, output, variables, workingDirectory, statementLog, null);
    }

    /**
     * @param dispatcher 预置的分派器；{@code null} 表示自建一个。
     *                   <p><b>为什么会传进来</b>：作业线程必须有**自己的一份**会话状态（独立连接、独立变量、
     *                   独立输出），但 {@code _JOB} 的管理器必须是**父脚本那一个**——否则作业里再起的孙作业
     *                   会落到另一个管理器上，定时点（屏障）也就跨不过去。作业侧因此把自己的
     *                   {@code CommandDispatcher}（共享父管理器的那个）交给这里。</p>
     */
    public ScriptContext(SqlExecutor sqlExecutor, ScriptOutput output, VariableResolver variables,
                         Path workingDirectory, StatementLog statementLog, CommandDispatcher dispatcher) {
        this.sqlExecutor = sqlExecutor;
        this.output = output;
        this.variables = variables;
        this.workingDirectory = workingDirectory;
        this.statementLog = statementLog == null ? StatementLog.disabled() : statementLog;
        this.dispatcher = dispatcher != null ? dispatcher : new CommandDispatcher(sqlExecutor, workingDirectory);
    }

    public SqlExecutor sqlExecutor() {
        return sqlExecutor;
    }

    public ScriptOutput output() {
        return output;
    }

    public VariableResolver variables() {
        return variables;
    }

    public Path workingDirectory() {
        return workingDirectory;
    }

    public CommandDispatcher dispatcher() {
        return dispatcher;
    }

    /** 语句级执行日志（{@code --logfile}）。 */
    public StatementLog statementLog() {
        return statementLog;
    }

    public ResultModel lastResult() {
        return lastResult;
    }

    public void setLastResult(ResultModel lastResult) {
        this.lastResult = lastResult == null ? ResultModel.empty() : lastResult;
    }

    public Whenever whenever() {
        return whenever;
    }

    public void setWhenever(Whenever whenever) {
        this.whenever = whenever == null ? Whenever.continueOnError() : whenever;
    }

    /** 错误计数（{@code _WHENEVER ERROR} 之外的错误一律累计；见 {@link #finalExitCode()}）。 */
    public int errorCount() {
        return errorCount;
    }

    /** 记一次错误（打印与 {@code _WHENEVER} 判定由 {@link ScriptRunner} 负责）。 */
    public void countError() {
        errorCount = errorCount + 1;
    }

    public int exitCode() {
        return exitCode;
    }

    public boolean exitRequested() {
        return exitRequested;
    }

    /** 请求立刻结束整次运行并返回指定退出码（{@code _EXIT n} / {@code _WHENEVER ERROR EXIT n}）。 */
    public void requestExit(int code) {
        this.exitCode = code;
        this.exitRequested = true;
    }

    /**
     * 进程退出码（§3.7）：
     * <ol>
     *   <li><b>显式非 0 码优先</b>（{@code _EXIT 3} / {@code _WHENEVER ERROR EXIT 3}）：脚本作者明确指定的失败码；</li>
     *   <li>否则**发生过错误就是 1**（含 {@code _ASSERT} 失败与 {@code _COMPARE} 失败）——
     *       {@code _EXIT 0} **不能**把已经发生的错误掩盖成成功，否则 CI 会把失败脚本判为通过；</li>
     *   <li>否则 0。</li>
     * </ol>
     */
    public int finalExitCode() {
        if (exitRequested && exitCode != 0) {
            return exitCode;
        }
        return errorCount > 0 ? 1 : 0;
    }

    // ---------------------------------------------------------------- _SET 选项

    /** 当前选项表（键小写）。 */
    public Map<String, String> options() {
        return Map.copyOf(options);
    }

    /** 选项表的固定顺序（{@code _SET} 无参打印用）。 */
    public List<String> optionOrder() {
        return OPTION_ORDER;
    }

    public String optionDefault(String name) {
        return OPTION_DEFAULTS.getOrDefault(name.toLowerCase(Locale.ROOT), "");
    }

    public String option(String name) {
        return options.get(name.toLowerCase(Locale.ROOT));
    }

    /** 选项名是否是已知选项。 */
    public boolean isKnownOption(String name) {
        return name != null && OPTION_DEFAULTS.containsKey(name.toLowerCase(Locale.ROOT));
    }

    public void setOption(String name, String value) {
        options.put(name.toLowerCase(Locale.ROOT), value.toLowerCase(Locale.ROOT));
    }

    /** {@code _SET FEEDBACK}：关闭时不打印 SQL 状态行（§4.3）。 */
    public boolean feedbackOn() {
        return !"off".equals(option("feedback"));
    }

    // ------------------------------------------------------------- 子脚本（_START）

    /** 进入一个脚本：压栈（深度即栈大小，由 {@link ScriptRunner} 限制上限）。 */
    public void enterScript(String displayName, Path scriptFile) {
        scriptNames.add(displayName == null ? "<script>" : displayName);
        // 用 List 而不是 ArrayDeque：stdin/文本脚本没有文件，ArrayDeque 不接受 null
        scriptFiles.add(scriptFile);
    }

    public void leaveScript() {
        scriptNames.remove(scriptNames.size() - 1);
        scriptFiles.remove(scriptFiles.size() - 1);
    }

    public int depth() {
        return scriptNames.size();
    }

    /** 当前脚本的显示名（错误文案用）。 */
    public String currentScriptName() {
        return scriptNames.isEmpty() ? "<none>" : scriptNames.get(scriptNames.size() - 1);
    }

    /** 当前脚本文件（stdin 或文本输入时为 null）。 */
    public Path currentScriptFile() {
        return scriptFiles.isEmpty() ? null : scriptFiles.get(scriptFiles.size() - 1);
    }

    // ------------------------------------------------------------------ 断言取值

    /**
     * {@code _ASSERT} 用的结果模型：最近一条 SQL 的结果 + 变量快照 + 引擎注入的
     * {@code RUN.EXITCODE}（{@code JOB.<名>.STATUS} 由 {@code _JOB} 的分派结果表达）。
     */
    public ResultModel assertModel() {
        Map<String, String> assertVariables = new LinkedHashMap<>(variables.snapshot());
        assertVariables.put("RUN.EXITCODE", String.valueOf(exitCode));
        ResultModel last = lastResult;
        return new ResultModel(last.errorCode(), last.rowCount(), last.status(), last.rows(),
                last.headers(), last.columnTypes(), assertVariables);
    }

    /** 收尾：关闭 SQL 执行层、作业管理器、SSH 会话、输出（spool 落盘）与执行日志。 */
    @Override
    public void close() {
        output.close();
        dispatcher.close();
        sqlExecutor.close();
        statementLog.close();
    }
}
