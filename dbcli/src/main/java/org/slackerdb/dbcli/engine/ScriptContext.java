package org.slackerdb.dbcli.engine;

import org.slackerdb.dbcli.assertion.ResultModel;
import org.slackerdb.dbcli.job.Job;
import org.slackerdb.dbcli.job.JobManager;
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
    private static final List<String> OPTION_ORDER = List.of(
            "echo", "feedback", "termout", "timing", "time",
            "outformat", "header", "linewidth", "colwidth",
            "autocommit", "maxrows", "timeout");

    /** 选项默认值（{@code _SET} 表的 "Default value" 列）。 */
    private static final Map<String, String> OPTION_DEFAULTS = Map.ofEntries(
            // 输入回显 / 摘要与错误 / 结果输出：默认全开，开箱行为与引入这三项之前一致（都由运行输出）
            Map.entry("echo", "on"),
            Map.entry("feedback", "on"),
            Map.entry("termout", "on"),
            // 每条语句后的耗时 / 系统时间：默认关（它们每次都不同，平时不该进屏幕）
            Map.entry("timing", "off"),
            Map.entry("time", "off"),
            // 结果怎么打印：表格、带表头、单格 40 列、整行 200 列
            Map.entry("outformat", "table"),
            Map.entry("header", "on"),
            Map.entry("linewidth", "200"),
            Map.entry("colwidth", "40"),
            Map.entry("autocommit", "on"),
            // 0 = 不限：默认行为必须与引入这些选项之前完全一致
            Map.entry("maxrows", "0"),
            Map.entry("timeout", "0"));

    /** 选项取值类型：布尔（ON/OFF）、非负整数，还是枚举取值。 */
    public enum OptionKind {
        BOOLEAN,
        INTEGER,
        CHOICE
    }

    /** 每个已知选项的取值类型（{@code _SET} 据此选校验分支，见 {@code ScriptRunner.runSet}）。 */
    private static final Map<String, OptionKind> OPTION_KINDS = Map.ofEntries(
            Map.entry("echo", OptionKind.BOOLEAN),
            Map.entry("feedback", OptionKind.BOOLEAN),
            Map.entry("termout", OptionKind.BOOLEAN),
            Map.entry("timing", OptionKind.BOOLEAN),
            Map.entry("time", OptionKind.BOOLEAN),
            Map.entry("outformat", OptionKind.CHOICE),
            Map.entry("header", OptionKind.BOOLEAN),
            Map.entry("linewidth", OptionKind.INTEGER),
            Map.entry("colwidth", OptionKind.INTEGER),
            Map.entry("autocommit", OptionKind.BOOLEAN),
            Map.entry("maxrows", OptionKind.INTEGER),
            Map.entry("timeout", OptionKind.INTEGER));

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

    private final Map<String, String> options = new LinkedHashMap<>(OPTION_DEFAULTS);

    /** 正在执行的脚本栈（栈顶 = 当前脚本；用于错误定位、错误文案与 {@code _START} 的相对路径回退）。 */
    private final List<ScriptFrame> frames = new ArrayList<>();

    private Whenever whenever = Whenever.continueOnError();

    private ResultModel lastResult = ResultModel.empty();

    private int errorCount;

    private int exitCode;

    /** 最近一次 {@code _START} 子脚本的退出码；没跑过子脚本时为 null（见 {@link #assertModel()}）。 */
    private Integer lastSubScriptExitCode;

    private boolean exitRequested;

    /**
     * 本次会话是否负责"作业失败传播"（默认 true；**作业线程里的上下文是 false**）。
     *
     * <p>为什么必须区分：作业线程与父脚本共享同一个 {@link CommandDispatcher}（因此也共享同一个
     * {@code JobManager}）。如果作业线程在收尾时也去补报/认领"失败的兄弟作业"，就会有两个后果：
     * ① 失败信息被写进**别的作业**的 {@code .err}；② 认领之后父脚本收尾时不再报它，
     * 于是"父脚本没 WAIT 过的失败作业"被静默放过——正是本阶段要修的毛病。
     * 作业自己的退出码也不该取决于兄弟作业的状态，所以 {@link #finalExitCode()} 同样跳过这条判断。</p>
     */
    private boolean jobFailureReporting = true;

    public ScriptContext(SqlExecutor sqlExecutor, ScriptOutput output, VariableResolver variables,
                         Path workingDirectory) {
        this(sqlExecutor, output, variables, workingDirectory, null);
    }

    /**
     * @param dispatcher 预置的分派器；{@code null} 表示自建一个。
     *                   <p><b>为什么会传进来</b>：作业线程必须有**自己的一份**会话状态（独立连接、独立变量、
     *                   独立输出），但 {@code _JOB} 的管理器必须是**父脚本那一个**——否则作业里再起的孙作业
     *                   会落到另一个管理器上，定时点（屏障）也就跨不过去。作业侧因此把自己的
     *                   {@code CommandDispatcher}（共享父管理器的那个）交给这里。</p>
     */
    public ScriptContext(SqlExecutor sqlExecutor, ScriptOutput output, VariableResolver variables,
                         Path workingDirectory, CommandDispatcher dispatcher) {
        this(sqlExecutor, output, variables, workingDirectory, dispatcher, true);
    }

    /**
     * @param jobFailureReporting {@code false} 表示这是**作业线程**的上下文：它不负责补报/认领
     *                            "失败的兄弟作业"，退出码也不取决于兄弟作业（见字段注释）
     */
    public ScriptContext(SqlExecutor sqlExecutor, ScriptOutput output, VariableResolver variables,
                         Path workingDirectory, CommandDispatcher dispatcher, boolean jobFailureReporting) {
        this.sqlExecutor = sqlExecutor;
        this.output = output;
        this.variables = variables;
        this.workingDirectory = workingDirectory;
        this.dispatcher = dispatcher != null ? dispatcher : new CommandDispatcher(sqlExecutor, workingDirectory);
        this.jobFailureReporting = jobFailureReporting;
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

    /** 本次会话是否负责"作业失败传播"（见字段注释；作业线程为 false）。 */
    public boolean jobFailureReporting() {
        return jobFailureReporting;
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
     *   <li>否则**发生过错误就是 1**（含 {@code _ASSERT} 失败、{@code _COMPARE} 失败、
     *       {@code _JOB WAIT} 等到的失败作业、以及等待超时）——
     *       {@code _EXIT 0} **不能**把已经发生的错误掩盖成成功，否则 CI 会把失败脚本判为通过；</li>
     *   <li>否则**有失败作业没被检查过也是 1**（见 {@link CommandDispatcher#hasUnacknowledgedJobFailures()}）：
     *       并发作业失败不能因为"脚本忘了 WAIT"就静默通过；</li>
     *   <li>否则 0。</li>
     * </ol>
     */
    public int finalExitCode() {
        if (exitRequested && exitCode != 0) {
            return exitCode;
        }
        if (errorCount > 0) {
            return 1;
        }
        if (jobFailureReporting && dispatcher.hasUnacknowledgedJobFailures()) {
            return 1;
        }
        return 0;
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

    /** 选项的取值类型（未知选项按布尔处理；调用方先用 {@link #isKnownOption} 挡住）。 */
    public OptionKind optionKind(String name) {
        return OPTION_KINDS.getOrDefault(name == null ? "" : name.toLowerCase(Locale.ROOT),
                OptionKind.BOOLEAN);
    }

    /**
     * 枚举型选项的合法取值（按给出顺序，供 {@code _SET} 校验与错误提示）。
     *
     * <p>非枚举型返回空列表：调用方据此判断"这个选项要不要做取值校验"。</p>
     */
    public List<String> optionChoices(String name) {
        String key = name == null ? "" : name.toLowerCase(Locale.ROOT);
        return switch (key) {
            // 结果格式：表格 / 竖排 / CSV
            case "outformat" -> List.of("table", "vertical", "csv");
            default -> List.of();
        };
    }

    public void setOption(String name, String value) {
        options.put(name.toLowerCase(Locale.ROOT), value.toLowerCase(Locale.ROOT));
    }

    /**
     * {@code _SET FEEDBACK}：关闭时**状态行（摘要）与错误消息**都不打印（§4.3）。
     *
     * <p>两者是同一类"这次执行怎么样了"的信息；错误计数与退出码不受影响
     * （不说 ≠ 没发生）。要连 CLI 自身消息与第三方日志一起关，用 {@code --silent}。</p>
     */
    public boolean feedbackOn() {
        return !"off".equals(option("feedback"));
    }

    /** {@code _SET ECHO}：是否把脚本里执行的 SQL/命令原文写进日志（默认 on）。 */
    public boolean echoOn() {
        return !"off".equals(option("echo"));
    }

    /** {@code _SET TERMOUT}：是否输出结果集（关闭时连 logfile/spool 也不写——"这批结果不要"）。 */
    public boolean termOutOn() {
        return !"off".equals(option("termout"));
    }

    /** {@code _SET TIMING}（默认 off）：每条语句跑完后是否在 stderr 打一行耗时。 */
    public boolean timingOn() {
        return "on".equals(option("timing"));
    }

    /** {@code _SET TIME}（默认 off）：每条语句跑完后是否在 stderr 打一行当前系统时间。 */
    public boolean timeOn() {
        return "on".equals(option("time"));
    }

    /** {@code _SET HEADER}（默认 on）：是否打印表头。 */
    public boolean headerOn() {
        return !"off".equals(option("header"));
    }

    /** {@code _SET LINEWIDTH}（默认 200）：一行最多多少显示列，超出换行。 */
    public int lineWidth() {
        return integerOption("linewidth");
    }

    /** {@code _SET COLWIDTH}（默认 40）：单元格最多多少显示列，超出用 {@code ...} 截断。 */
    public int colWidth() {
        return integerOption("colwidth");
    }

    /** 读一个整数选项（解析失败按 0 处理；{@code _SET} 已经校验过取值）。 */
    private int integerOption(String name) {
        try {
            return Integer.parseInt(option(name));
        } catch (RuntimeException unparsable) {
            return 0;
        }
    }

    // ------------------------------------------------------------- 子脚本（_START）

    /**
     * 一段正在执行的脚本（栈帧）。
     *
     * <p>为什么需要显式的栈帧：{@code _START} 会把"另一个脚本"压进同一个上下文，于是错误必须能回答
     * "哪个脚本的第几行"；只存一个名字做不到这一点（见 {@link #locationPrefix()}）。</p>
     */
    private static final class ScriptFrame {

        private final String name;
        private final Path file;
        /** 是否参与错误定位（交互式控制台为 false：人手敲的输入没有"行号"这回事）。 */
        private final boolean located;
        private int line;

        private ScriptFrame(String name, Path file, boolean located) {
            this.name = name;
            this.file = file;
            this.located = located;
        }

        private void setLine(int line) {
            this.line = line;
        }
    }

    /**
     * 进入一个脚本：压栈（深度即栈大小，由 {@link ScriptRunner} 限制上限）。
     *
     * @param displayName 显示名（错误定位用；交互式控制台是 {@code <console>}）
     * @param scriptFile  脚本文件（stdin/文本输入为 null）
     */
    public void enterScript(String displayName, Path scriptFile) {
        enterScript(displayName, scriptFile, true);
    }

    /**
     * 进入一个脚本并指定它是否参与错误定位。
     *
     * <p>交互式控制台的会话用 {@code located=false}：那里的"第几行"对使用者没有意义，
     * 给每条错误加 {@code <console>:3:} 只会变成噪音；而 {@code --execute}/{@code --profile}/
     * {@code _START} 子脚本/作业脚本都是 {@code located=true}。</p>
     */
    public void enterScript(String displayName, Path scriptFile, boolean located) {
        frames.add(new ScriptFrame(displayName == null ? "<script>" : displayName, scriptFile, located));
    }

    public void leaveScript() {
        frames.remove(frames.size() - 1);
    }

    /**
     * 当前会话是不是**脚本会话**（{@code --execute}/{@code --profile}/{@code _START}/作业脚本）。
     *
     * <p>交互式控制台返回 {@code false}。用途只有一个：{@code _SET ECHO} 只回显脚本里执行的语句
     * ——控制台里敲的那一行终端已经显示过了，再回显一遍只是重复（SQL*Plus 的 ECHO 同样只作用于脚本）。</p>
     */
    public boolean isScriptSession() {
        return !frames.isEmpty() && frames.get(frames.size() - 1).located;
    }

    public int depth() {
        return frames.size();
    }

    /** 当前脚本的显示名（错误文案用）。 */
    public String currentScriptName() {
        return frames.isEmpty() ? "<none>" : frames.get(frames.size() - 1).name;
    }

    /** 当前脚本文件（stdin 或文本输入时为 null）。 */
    public Path currentScriptFile() {
        return frames.isEmpty() ? null : frames.get(frames.size() - 1).file;
    }

    /**
     * 记下当前脚本正在执行的那条语句的起始行号（1 基）。
     *
     * <p>由 {@code ScriptSession} 在把一段候选文本交给引擎之前设置：一段多行语句的"位置"是它的第一行，
     * 而不是报错时已经读到的最后一行。</p>
     */
    public void setCurrentLine(int line) {
        if (!frames.isEmpty()) {
            frames.get(frames.size() - 1).setLine(line);
        }
    }

    /**
     * 错误前缀（{@code "script.sql:12: "}；没有可定位的帧时返回空串）。
     *
     * <p>{@code _START} 嵌套时按外层到内层拼接：{@code a.sql:12 → b.sql:3: }——
     * 只有内层行号不够用，因为同一个子脚本可能被多处调用。</p>
     *
     * <p>只有 {@code located} 且已 SetLine 过的帧才出现：控制台会话、尚未开始执行的帧都不会留下
     * {@code name:0} 这种半成品。</p>
     */
    public String locationPrefix() {
        StringBuilder builder = new StringBuilder();
        for (ScriptFrame frame : frames) {
            if (!frame.located || frame.line <= 0) {
                continue;
            }
            if (builder.length() > 0) {
                builder.append(" → ");
            }
            builder.append(frame.name).append(':').append(frame.line);
        }
        return builder.length() == 0 ? "" : builder + ": ";
    }

    // ------------------------------------------------------------------ 断言取值

    /**
     * {@code _ASSERT} 用的结果模型：最近一条 SQL 的结果 + 变量快照 + 引擎注入的
     * {@code RUN.EXITCODE} 与 {@code JOB.<名>.STATUS/EXITCODE}。
     *
     * <p>{@code RUN.EXITCODE} 的语义按文档来：**最近一次 {@code _START} 子脚本的退出码**；
     * 没跑过子脚本时退回"本次会话到目前为止的退出码"（{@code _EXIT}/{@code _WHENEVER} 设定的那个）。</p>
     */
    public ResultModel assertModel() {
        Map<String, String> assertVariables = new LinkedHashMap<>(variables.snapshot());
        assertVariables.put("RUN.EXITCODE", String.valueOf(
                lastSubScriptExitCode != null ? lastSubScriptExitCode : exitCode));
        // 作业状态：只有真正用过 _JOB（管理器已存在）时才取，避免为一条断言创建一个管理器
        JobManager jobs = dispatcher.jobManager();
        if (jobs != null) {
            for (Job job : jobs.jobs()) {
                assertVariables.put("JOB." + job.name() + ".STATUS", job.state().name());
                assertVariables.put("JOB." + job.name() + ".EXITCODE", String.valueOf(job.exitCode()));
            }
        }
        ResultModel last = lastResult;
        return new ResultModel(last.errorCode(), last.rowCount(), last.status(), last.rows(),
                last.headers(), last.columnTypes(), assertVariables);
    }

    /** 记录一次 {@code _START} 子脚本的退出码（{@code RUN.EXITCODE} 取值）。 */
    public void setLastSubScriptExitCode(int exitCode) {
        this.lastSubScriptExitCode = exitCode;
    }

    /** 收尾：关闭 SQL 执行层、作业管理器、SSH 会话与输出（spool/tee 落盘）。 */
    @Override
    public void close() {
        output.close();
        dispatcher.close();
        sqlExecutor.close();
    }
}
