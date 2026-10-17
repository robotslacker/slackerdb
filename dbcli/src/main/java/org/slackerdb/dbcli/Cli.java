package org.slackerdb.dbcli;

import org.slackerdb.common.utils.AppDaemon;
import org.slackerdb.common.utils.OSUtil;
import org.slackerdb.dbcli.compare.LineRules;
import org.slackerdb.dbcli.daemon.CliDaemon;
import org.slackerdb.dbcli.daemon.PidFile;
import org.slackerdb.dbcli.engine.ScriptContext;
import org.slackerdb.dbcli.engine.ScriptOutput;
import org.slackerdb.dbcli.engine.ScriptRunner;
import org.slackerdb.dbcli.engine.VariableResolver;
import org.slackerdb.dbcli.repl.InteractiveConsole;
import org.slackerdb.dbcli.repl.JLineLineSource;
import org.slackerdb.dbcli.repl.LineSource;
import org.slackerdb.dbcli.report.ReferenceReport;
import org.slackerdb.dbcli.sql.JdbcSqlExecutor;
import org.slackerdb.dbcli.sql.RenderOptions;
import org.slackerdb.dbcli.sql.SqlExecutor;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Spec;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * dbcli 顶层命令：参数解析 + **批处理入口**（{@code --execute} / stdin 管道）。
 *
 * <p><b>为什么没有配置文件</b>：dbcli 只用项目自带的 {@code org.slackerdb.jdbc.Driver}，
 * 没有"多数据库驱动注册表"（每个库的 jar 名、驱动类、URL 模板）可配，因此不引入配置文件；
 * 字符集/超时/输出格式这些运行期选项走命令行参数与脚本内的 {@code _SET}，
 * 避免"配置散落在文件里"这种命令行工具不该有的行为。</p>
 *
 * <p>为什么用 picocli：需要自动 help、类型校验、可重复选项这几项能力。
 * 本仓原有的 {@code AppDaemon.parse} 只支持 {@code --k v} 且"第二个位置参数直接抛异常"
 * （common/.../AppDaemon.java:112-115），无法承载 {@code dbcli --execute x.sql --var a=1} 这类形态，
 * 因此参数解析独立用 picocli；{@code AppDaemon} 负责守护进程那部分职责
 * （取值解析、子进程命令行拼装、拉起后台副本），两边的取值规则只有一份实现。</p>
 *
 * <h2>运行形态</h2>
 * <ul>
 *   <li>{@code dbcli}（无参数、{@code System.console() != null}）：进入 <b>JLine 交互式控制台</b>；
 *       输入就是脚本行，逐行喂给 {@code engine.ScriptRunner}（与批处理同一条执行路径）；</li>
 *   <li>{@code dbcli --execute a.sql [--profile p.sql] [--var k=v] [--logon user@host:port/db]
 *       [--logfile x.txt] [--silent]}：跑完脚本退出，<b>脚本退出码就是进程退出码</b>（§3.7）；</li>
 *   <li>{@code dbcli --execute -}：从 stdin 读脚本（管道形态）；不带 {@code --execute} 但 stdin
 *       <b>非交互且有内容</b>时也按脚本执行（{@code type a.sql | dbcli}）；</li>
 *   <li>{@code dbcli --daemon true --pidfile p --execute soak.sql}：把脚本放到后台跑，
 *       父进程立即返回并打印副本的 pid；<b>没有子命令</b> —— 不带 {@code --daemon} 就是前台运行；</li>
 *   <li>{@code --profile} 在主脚本/控制台<b>之前</b>执行（可重复，按给定顺序），
 *       它设置的变量与打开的连接对后续可见；</li>
 *   <li>{@code --logfile} 把本次运行的<b>数据输出</b>（与 stdout 相同的内容）写进文件，
 *       交互式形态下记的就是<b>当前会话</b>的操作结果；它同时是 {@code --reference} 的
 *       "实际输出文件"（两者一起用时比对的就是它）；</li>
 *   <li>无参数但 stdin 不是终端且没有内容时：打印用法帮助并退出 0（{@code --help} 也走这条）；</li>
 *   <li>工作目录：{@code --execute <file>} 时是该脚本所在目录（脚本里的相对路径都以它为基准），
 *       stdin 与控制台形态下是进程当前目录；{@code --pidfile} <b>不受</b>这条影响
 *       （它按进程当前目录解析）。</li>
 *   <li>连接参数：{@code --logon} 优先；没给它时才用环境变量 {@code SLACKERDB_LOGON}
 *       （同义、同格式，不带 {@code jdbc:slackerdb:} 前缀）；两者都没有就不自动连接。</li>
 * </ul>
 *
 * <p><b>怎么判断"stdin 是交互式终端"</b>：用 {@code System.console() != null}。已知边界：
 * 某些 Windows 终端（mintty / Git Bash）与 IDE 控制台里 {@code System.console()} 返回 null，
 * 这时 dbcli 会按"非交互"处理（stdin 没有内容就打印帮助）——
 * 要在那种环境里跑控制台可以用 {@link #setLineSource(LineSource)} 注入取行来源（测试与嵌入走这条路），
 * 或者用真实支持控制台的终端。</p>
 *
 * <p><b>版本与构建时间只从 {@code --version} 出</b>（见 {@link BuildInfo}）：横幅只打印客户端名字，
 * {@code --help} 里不出现版本信息 —— 版本串含构建时刻，放进每次启动都出现的横幅
 * 或纯用法帮助里只会变成噪音。</p>
 *
 * @see BuildInfo 版本信息的来源与打印口径（{@code --version} 是唯一入口）
 * @see CliVersionProvider
 */
@Command(
        name = "dbcli",
        header = "dbcli (SlackerDB command line client)",
        description = "Interactive console, batch script runner (SQL + commands + assertions) and "
                + "file comparer for SlackerDB.",
        footer = {
                "",
                "Without --execute: an interactive stdin starts the console, a piped stdin is read",
                "as a script, and neither prints this help.",
                "With --daemon true the script runs in the background and the parent returns at once.",
                "",
                "Documentation:",
                "  Inside a session, _HELP lists every command and _HELP <command> describes one.",
                "  The user manual (README.adoc / README-CN.adoc, also shipped as PDF) covers the",
                "  same ground."
        },
        mixinStandardHelpOptions = true,
        versionProvider = CliVersionProvider.class,
        sortOptions = false
)
public class Cli implements Callable<Integer> {

    /** 提供**默认** logon 参数的环境变量名（与 {@code --logon} 同义、同格式；命令行优先）。 */
    static final String LOGON_ENV = "SLACKERDB_LOGON";

    /** 探测"stdin 里有没有脚本"的最长等待；超时就当作没有（见 {@link #readStdinIfAvailable()}）。 */
    private static final long STDIN_PROBE_TIMEOUT_MILLIS = 1500;

    /** 轮询 stdin 的间隔（不阻塞、不起线程）。 */
    private static final long STDIN_POLL_INTERVAL_MILLIS = 20;

    /** 进入交互式控制台时不打印横幅（横幅走 stderr，内容只有客户端名字，见 {@code InteractiveConsole}）。 */
    @Option(
            names = "--nologo",
            description = "Do not print the startup banner when the interactive console starts."
    )
    private boolean noLogo;

    /** 批处理脚本；{@code -} 表示从 stdin 读。 */
    @Option(
            names = "--execute",
            paramLabel = "<script>",
            description = "Run the script file and exit; use '-' to read the script from stdin."
    )
    private String execute;

    /**
     * 启动时连接（{@code user@host[:port][/service]}，口令形态也接受）。
     *
     * <p>没给这个选项时才看环境变量 {@link #LOGON_ENV}（见 {@link #resolveLogon()}）：
     * 两者同义、同格式，命令行**优先**。因此"默认连接参数"可以放在环境里，
     * 而某一次运行仍能临时覆盖它。</p>
     */
    @Option(
            names = "--logon",
            paramLabel = "<user@host[:port][/service]>",
            description = "Connect before running the script (the server has no authentication yet); "
                    + "defaults to the " + LOGON_ENV + " environment variable, which this option overrides."
    )
    private String logon;

    /**
     * 变量（可重复）。
     *
     * <p>脚本里的占位符**只有** {@code ${name}} 一种写法（历史文档里出现过的双花括号写法已不支持，
     * 它现在是普通文本）。解析顺序只有三步：已定义的变量（{@code _SET} / {@code --var} / {@code ARGVn}）
     * → 同名环境变量 → 都没有则原样保留。</p>
     *
     * <p>注意 {@code $${name}}：picocli 会把帮助文本里的 {@code ${...}} 当**变量**插值
     * （不转义就被替换成 null），双写美元符才是显示一个真实的 {@code ${name}}。</p>
     */
    @Option(
            names = "--var",
            paramLabel = "NAME=VALUE",
            description = "Define a script variable; repeatable. Used by $${name}. An undefined name "
                    + "falls back to the same-named environment variable, and is left as written otherwise."
    )
    private List<String> variables = new ArrayList<>();

    /**
     * 少打印：**只留数据**（查询结果、{@code _ECHO} 的文本），不打印状态行
     * （{@code 2 rows selected.}/{@code Assert successful.}/{@code Compare failed.}…）；
     * 错误照旧走 stderr（它不占 stdout，也不参与逐字节比对）。
     */
    @Option(
            names = "--silent",
            description = "Suppress status lines on stdout; data and errors are still printed."
    )
    private boolean silent;

    /**
     * 把本次运行的数据输出写成文件：内容与 stdout **相同**（同一份 tee，见 {@link ScriptOutput}）。
     *
     * <p>它有两个用途：给人留下"这次跑了什么结果"的证据；
     * 以及作为 {@code --reference} 的"实际输出文件"（两者同时给出时，比对的对象就是这个文件）。
     * 交互式形态下它记的是**当前会话**的操作结果。</p>
     *
     * <p>相对路径按**工作目录**解析（与脚本里的相对路径、{@code --profile} 同一条规则）。</p>
     */
    @Option(
            names = "--logfile",
            paramLabel = "<file>",
            description = "Write this run's data output (the same content as stdout) to <file>; "
                    + "in the console it records the current session. Also the actual output file "
                    + "used by --reference."
    )
    private String logFile;

    /**
     * golden 比对：脚本/控制台结束后把这次运行真实的数据输出与参考文件比一遍，
     * 并在参考文件旁边写 {@code .suc} / {@code .dif} / {@code .rpt}（见 {@link ReferenceReport}）。
     *
     * <p>与 {@code _COMPARE} 不同，这条路径**固定用严格选项**（大小写敏感、不 trim、不开 mask/skip），
     * 理由见 {@link ReferenceReport} 的类注释：golden 比对不能"帮输出抹平差异"。</p>
     */
    /**
     * golden 比对（{@code --reference} / {@code --ref}）：给了它才进入"一条龙"——
     * 这次运行的数据输出会写到 {@code <脚本>.log}（除非另给 {@code --logfile}），收尾再与这份 ref 比对。
     *
     * <p>ref 不存在时**待录制**：打印 review 提示和一条 copy 命令、退出 0（第一次运行不该红）。
     * 比对口径固定严格（大小写敏感、不剥空白），**唯一的放宽手段是脚本里声明的
     * {@code _COMPARE MASKLINE/SKIPLINE}** —— 内置比对继承这些规则，不做任何自动识别。</p>
     */
    @Option(
            names = {"--reference", "--ref"},
            paramLabel = "<file>",
            description = "Compare this run's data output with this golden file; the run log is "
                    + "written next to the script. A missing reference is pending (exit 0) with the "
                    + "commands to record it; a mismatch exits with 1."
    )
    private String reference;

    /**
     * {@code --reference} 产物的目录（{@code --report-dir <dir>}）。
     *
     * <p>默认写在参考文件旁边。参考文件通常位于只读夹具或受版本控制的目录，往里写
     * {@code .suc/.dif/.rpt} 会污染工作区；给一个目录之后 CI 也能集中收集报告。</p>
     */
    @Option(
            names = "--report-dir",
            paramLabel = "<dir>",
            description = "Write the --reference artifacts (.suc/.dif/.rpt) into this directory instead "
                    + "of next to the golden file. Requires --reference."
    )
    private String reportDir;

    /**
     * 结果集输出格式：{@code table}（默认，今天的表格）或 {@code csv}、{@code vertical}。
     *
     * <p>它只改"怎么打印"，不改查询：同一个脚本换格式，数据库看到的东西完全一样。</p>
     */
    @Option(
            names = "--format",
            paramLabel = "<format>",
            description = "Result format: table (default), vertical or csv."
    )
    private String format = "table";

    /** {@code --no-header}：不打印表头行（表格省掉表头与分割线；CSV 省掉第一行）。 */
    @Option(
            names = "--no-header",
            description = "Do not print the header row."
    )
    private boolean noHeader;

    /** {@code --null <文本>}：NULL 的显示文本（默认 {@code <null>}）。 */
    @Option(
            names = "--null",
            paramLabel = "<text>",
            description = "Text used for NULL values (default: <null>)."
    )
    private String nullText = "<null>";

    /**
     * {@code --max-col-width <n>}：给人看的格式里单元格的最大显示宽度（0 = 不限）。
     *
     * <p>只作用于 table/vertical；CSV 是导出格式，截断会毁数据，因此不受它影响。</p>
     */
    @Option(
            names = "--max-col-width",
            paramLabel = "<n>",
            description = "Maximum display width of a cell in table/vertical output (0 = no limit)."
    )
    private int maxColWidth;

    /**
     * {@code --timing}：每条语句执行后在 **stderr** 打印一行 {@code Time: 1.234 ms}。
     *
     * <p>刻意不进 stdout：stdout 是数据通道（要进 log / golden），耗时每次运行都不同。</p>
     */
    @Option(
            names = "--timing",
            description = "Print per-statement elapsed time on stderr."
    )
    private boolean timing;

    /**
     * 启动脚本（可重复，按给定顺序）：在主脚本/控制台**之前**执行。
     *
     * <p>用途是统一的初始化：{@code _connect}、{@code _SET} 写在 profile 里，
     * 后续脚本与控制台直接可见（同一个 {@code ScriptContext}）。需要预置一批变量时，
     * 用一个先把变量 {@code _SET} 好的 profile 脚本正是推荐做法（代替以前的映射文件）。</p>
     */
    @Option(
            names = "--profile",
            paramLabel = "<script>",
            description = "Run this script before the main script / console; repeatable."
    )
    private List<String> profiles = new ArrayList<>();

    /**
     * 转后台运行：{@code --daemon true|false}，裸写 {@code --daemon} 等价于 true。
     *
     * <p>取值判定交给 {@code AppDaemon.parseDaemonFlag}（写错直接报错，不静默当前台运行）；
     * 后台形态必须与 {@code --execute <file>}/stdin 管道一起用，并且必须给 {@code --pidfile}
     * （否则那个后台进程再也找不到了）。</p>
     */
    @Option(
            names = "--daemon",
            arity = "0..1",
            fallbackValue = "true",
            paramLabel = "true|false",
            description = "Run the script in the background: true|false; a bare --daemon means true. "
                    + "Requires --pidfile. Default: false."
    )
    private String daemon;

    /**
     * pidfile：后台副本把自己的 pid 写进去。
     *
     * <p>相对路径按**进程当前目录**解析（与 {@code --logfile} 那条"按工作目录/脚本目录"的规则不同：
     * pidfile 是控制面文件，不该随脚本位置变化）。</p>
     */
    @Option(
            names = "--pidfile",
            paramLabel = "<file>",
            description = "PID file: the background copy writes its own pid into it. Relative paths are "
                    + "resolved against the process working directory."
    )
    private String pidFile;

    /**
     * 内部选项：这次运行结束后删掉 {@code --execute} 指向的脚本文件。
     *
     * <p>只有一种用法：{@code --daemon} + stdin 管道时，父进程把读到的脚本落成一个临时文件交给副本
     * （管道里的字节只能被读一次，副本自己读只会拿到 EOF），副本跑完把这个临时脚本删掉。
     * 因此它对用户隐藏（help 里不出现），也不该手工使用。</p>
     */
    @Option(names = "--daemon-script-temp", hidden = true)
    private boolean daemonScriptTemp;

    @Spec
    private CommandSpec spec;

    /** 脚本来源；默认 {@code System.in}。 */
    private InputStream stdin = System.in;

    /** stdin 读取失败的原因（null 表示没出错）；用于区分"没有内容"与"读失败"。 */
    private String stdinError;

    /**
     * 交互式控制台的取行来源（null 表示"按需创建 JLine 终端"）。
     *
     * <p>公开的原因与 {@link #setStdin(InputStream)} 一致：把 dbcli 当库嵌进别的程序时要能换掉终端；
     * 测试正是靠它注入"预置输入行"，从而在**没有 TTY** 的环境里验证控制台行为
     * （控制台与批处理必须行为一致，这条注入点是验证手段）。</p>
     */
    private LineSource lineSource;

    /**
     * 替换脚本来源（管道形态的 {@code --execute -} 与"非交互 stdin 有内容"都读它）。
     *
     * <p>公开的原因：把 dbcli 当库嵌进别的程序时要能换掉 stdin；测试也用它避免真的去读进程标准输入。</p>
     */
    public void setStdin(InputStream stdin) {
        this.stdin = stdin;
    }

    /**
     * 替换交互式控制台的取行来源（测试注入"预置输入行"用；见 {@link LineSource}）。
     *
     * <p>注入之后即视为"要进控制台"，不再探测 stdin——这正是无 TTY 环境下的单测入口。
     * 该来源的所有权仍属于调用方，dbcli 不会关闭它。</p>
     */
    public void setLineSource(LineSource lineSource) {
        this.lineSource = lineSource;
    }

    @Override
    public Integer call() {
        Map<String, String> variableTable = parseVariables();
        PrintWriter out = spec.commandLine().getOut();
        PrintWriter err = spec.commandLine().getErr();

        // 输出格式：写错当场报用法错误（不带着"未知格式"跑完整个脚本才发现）
        RenderOptions.Format outputFormat;
        try {
            outputFormat = RenderOptions.parseFormat(format);
        } catch (IllegalArgumentException badFormat) {
            err.println("Unknown --format value [" + format + "]; use " + RenderOptions.validFormats() + ".");
            err.flush();
            return CliDaemon.EXIT_USAGE;
        }
        if (maxColWidth < 0) {
            err.println("--max-col-width must be zero or a positive number.");
            err.flush();
            return CliDaemon.EXIT_USAGE;
        }
        RenderOptions renderOptions = new RenderOptions(outputFormat, !noHeader,
                nullText == null ? "<null>" : nullText, maxColWidth);


        // ------------------------------------------------------------ 守护进程参数
        AppDaemon.DaemonIntent daemonIntent;
        try {
            // 取值判定走 AppDaemon：--daemon maybe 这类**直接报错**，不静默当前台运行
            daemonIntent = CliDaemon.intent(daemon);
        } catch (IllegalArgumentException invalidDaemon) {
            err.println(invalidDaemon.getMessage());
            err.flush();
            return CliDaemon.EXIT_USAGE;
        }
        boolean daemonMode = daemonIntent.requested();
        // 后台进程必须能被找到：没给 --pidfile 就无从查它的死活
        if (daemonMode && (pidFile == null || pidFile.isBlank())) {
            err.println(CliDaemon.MISSING_PIDFILE);
            err.flush();
            return CliDaemon.EXIT_USAGE;
        }

        String stdinScript = null;
        if ("-".equals(execute)) {
            stdinScript = readAllStdin();
            if (stdinScript == null) {
                return 1;
            }
        } else if (execute == null && lineSource == null) {
            stdinScript = readStdinIfAvailable();
            if (stdinScript == null && stdinError != null) {
                return 1;
            }
        }

        // 默认行为：控制台可用（System.console() != null）就进交互式控制台；注入了取行来源（嵌入/测试）同理
        boolean consoleMode = execute == null && stdinScript == null
                && (lineSource != null || System.console() != null);
        if (daemonMode && execute == null && stdinScript == null) {
            // --daemon 只允许配合脚本执行：控制台（stdin 是终端）与"没有输入"都不行 ——
            // 后台跑一个没人看的控制台没有意义，而且它的输出去向也说不清
            err.println(CliDaemon.REQUIRES_SCRIPT);
            err.flush();
            return CliDaemon.EXIT_USAGE;
        }
        if (execute == null && stdinScript == null && !consoleMode) {
            // 没有可执行动作（无参数、stdin 不是终端也没有内容）时打印用法帮助。
            // 不用 System.out 直接打印：picocli 的 usage 写到注入的 out 流，测试才能拿到。
            spec.commandLine().usage(out);
            out.flush();
            return 0;
        }
        Path scriptFile = execute == null || "-".equals(execute)
                ? null : Path.of(execute).toAbsolutePath().normalize();
        if (scriptFile != null && !Files.isRegularFile(scriptFile)) {
            err.println("Script file [" + execute + "] does not exist.");
            err.flush();
            return 1;
        }

        if (daemonMode) {
            // 先在本进程把"脚本在不在"这类能立刻判断的事判掉，再 fork：否则错误只能落在后台副本的
            // 输出里（POSIX 上那份输出是 /dev/null），使用者看到的是"父进程等 pidfile 等到超时"。
            Integer daemonExitCode = startDaemon(stdinScript, out, err);
            if (daemonExitCode != null) {
                return daemonExitCode;
            }
            // 返回 null = 开发模式（不是从 jar 启动）：脱离不了当前进程，继续**前台**跑，
            // --pidfile 照旧会写，这样"起不来后台"时使用者仍然拿得到那个 pid
        }

        // 工作目录 = 脚本所在目录（脚本里的相对路径都以它为准）；stdin 与控制台用进程当前目录
        Path workingDirectory = scriptFile == null || scriptFile.getParent() == null
                ? Path.of("").toAbsolutePath() : scriptFile.getParent();

        // --ref（--reference 的别名）：**给了它才进入"一条龙"**——隐含 log + 收尾比对；
        // 不给就是普通客户端（不落 log、不读 ref、不比对），行为与以前完全一致。
        Path referenceFile = reference == null ? null : resolve(workingDirectory, reference);
        Path logFileTarget = logFile == null ? null : resolve(workingDirectory, logFile);
        if (referenceFile != null) {
            Path referenceDirectory = referenceFile.getParent();
            if (referenceDirectory != null && !Files.isDirectory(referenceDirectory)) {
                // 目录都不在 ⇒ 显然是路径写错，不能当成"还没定稿"（否则会永远 pending、永远绿）
                err.println("Reference directory [" + referenceDirectory + "] does not exist.");
                err.flush();
                return 1;
            }
            if (logFileTarget == null) {
                // "--execute 自带 --logfile"：有脚本名才能派生 log；stdin/控制台没有，必须显式给
                if (scriptFile == null) {
                    err.println("--ref needs a script to name the run log; "
                            + "use --logfile <file> with stdin or the console.");
                    err.flush();
                    return CliDaemon.EXIT_USAGE;
                }
                logFileTarget = defaultRunLog(scriptFile);
            }
        }
        if (reportDir != null && referenceFile == null) {
            // 产物目录只为 --reference 存在：少了参考文件就没有"比对产物"这回事，写错要当场说清
            err.println("--report-dir requires --reference.");
            err.flush();
            return CliDaemon.EXIT_USAGE;
        }
        Path reportDirectory = reportDir == null ? null : resolve(workingDirectory, reportDir);
        // 有 --ref 时 log 一定存在（显式 --logfile 或上面派生出来的）；它就是这次运行的"被比对产物"
        Path actualOutputFile = referenceFile == null ? null : logFileTarget;

        VariableResolver resolver = new VariableResolver(variableTable);

        // --pidfile：真正在跑脚本的进程把自己的 pid 写进去（后台副本就是靠这一步被使用者找到）。
        // 放在这里而不是更早：前面的每一处早退都是"这次运行没跑起来"，那时不该留下一个 pidfile。
        PidFile pidFileHolder = null;
        if (pidFile != null && !pidFile.isBlank()) {
            pidFileHolder = new PidFile(resolvePidFile(pidFile));
            try {
                pidFileHolder.writeCurrent();
            } catch (IOException pidFailed) {
                err.println(CliDaemon.cannotWritePidFile(pidFile, messageOf(pidFailed)));
                err.flush();
                return CliDaemon.EXIT_ERROR;
            }
        }

        try (SqlExecutor executor = new JdbcSqlExecutor();
             ScriptOutput scriptOutput = new ScriptOutput(out, err, silent);
             ScriptContext context = new ScriptContext(executor, scriptOutput, resolver, workingDirectory)) {
            // 输出格式与 --timing 属于"怎么打印"：在跑任何脚本（含 profile）之前就定下来
            scriptOutput.setRenderOptions(renderOptions);
            scriptOutput.setTiming(timing);
            // CSV 是机器可读格式：状态行不进 stdout，否则导出文件无法被解析（错误仍走 stderr）
            scriptOutput.setMachineReadable(outputFormat == RenderOptions.Format.CSV);
            // --logfile（或 --ref 隐含的 <脚本>.log）：把这次运行的数据输出写进文件
            if (logFileTarget != null) {
                try {
                    scriptOutput.startTee(logFileTarget);
                } catch (IOException logFailed) {
                    err.println("Cannot write the log file [" + logFileTarget + "]: "
                            + messageOf(logFailed));
                    err.flush();
                    return 1;
                }
            }
            String scriptName = scriptFile != null
                    ? scriptFile.getFileName().toString()
                    : (stdinScript != null ? "<stdin>" : "<console>");
            ScriptRunner runner = new ScriptRunner(context);
            // 连接参数：命令行 --logon 优先，没给才用环境变量 SLACKERDB_LOGON；两者都没有就不自动连接
            LogonRequest logonRequest = resolveLogon();
            if (logonRequest != null) {
                if (logonRequest.hasLineBreak()) {
                    // 多行校验只有这一份：命令行与环境变量走同一条判定
                    err.println("Invalid " + logonRequest.label()
                            + " value: it must be a single line.");
                    err.flush();
                    return 1;
                }
                if (logonRequest.fromEnvironment()) {
                    // 可观测：说明这次用的是环境变量（stderr；stdout 只放数据，多一行都不行）
                    err.println("[dbcli] Using " + LOGON_ENV + " for the initial connection.");
                    err.flush();
                }
                // 与 --logon 同一条路径：就是一行 `_connect`，复用同一段分派/报错，退出码语义也一致
                int connectCode = runner.runText("_connect " + logonRequest.value(), "<logon>", List.of());
                if (connectCode != 0) {
                    return finish(connectCode, scriptOutput, scriptName, actualOutputFile,
                            referenceFile, reportDirectory, context, err);
                }
            }
            int profileCode = runProfiles(runner, err, workingDirectory);
            if (profileCode != 0) {
                return finish(profileCode, scriptOutput, scriptName, actualOutputFile, referenceFile,
                        reportDirectory, context, err);
            }
            if (context.exitRequested()) {
                // profile 里的 _EXIT/_QUIT 是"整次运行到此为止"（与控制台/批处理同一语义）
                return finish(context.finalExitCode(), scriptOutput, scriptName, actualOutputFile,
                        referenceFile, reportDirectory, context, err);
            }
            int runCode;
            if (consoleMode) {
                runCode = runConsole(runner, context, err);
            } else if (scriptFile != null) {
                runCode = runner.runFile(scriptFile, List.of());
            } else {
                runCode = runner.runText(stdinScript, "<stdin>", List.of());
            }
            return finish(runCode, scriptOutput, scriptName, actualOutputFile, referenceFile,
                    reportDirectory, context, err);
        } finally {
            // pidfile 同理：正常/异常退出都尽力清理（被强杀时没机会走到这里，由使用者自行处理）
            if (pidFileHolder != null) {
                pidFileHolder.deleteQuietly();
            }
            // stdin 管道形态的临时脚本（见 --daemon-script-temp）：副本是本进程，跑完就删
            if (daemonScriptTemp && scriptFile != null) {
                deleteQuietly(scriptFile);
            }
        }
    }

    /**
     * 这次运行真正要用的 logon 参数：{@code --logon} 优先，其次环境变量 {@link #LOGON_ENV}。
     *
     * <p>环境变量只在**没给** {@code --logon} 时才看；两者都没有（或环境变量是空白）返回 null，
     * 于是不自动连接 —— 与没有这个环境变量时的行为完全一致。</p>
     *
     * <p>为什么只在这里归一化一次：连接动作只有"一行 {@code _connect}"这一条实现，
     * 两种来源只是取值不同，多行校验与分派/报错路径都必须共用，
     * 否则环境变量迟早长出一套自己的连接规则。</p>
     *
     * @return 连接请求；null 表示既不连接也不报错（现状）
     */
    private LogonRequest resolveLogon() {
        if (logon != null) {
            return new LogonRequest(logon, false);
        }
        String fromEnvironment = System.getenv(LOGON_ENV);
        if (fromEnvironment == null || fromEnvironment.isBlank()) {
            return null;
        }
        return new LogonRequest(fromEnvironment, true);
    }

    /**
     * 一次连接请求：取值 + 它从哪来（命令行还是环境变量）。
     *
     * @param value           与 {@code --logon} 同格式的取值
     *                        （{@code [user@]host[:port][/service][?k=v]}，不带 {@code jdbc:} 前缀）
     * @param fromEnvironment true 表示来自 {@link #LOGON_ENV}
     */
    private record LogonRequest(String value, boolean fromEnvironment) {

        /** 出错时按来源报：使用者一眼能看出这次用的是命令行还是环境变量。 */
        String label() {
            return fromEnvironment ? LOGON_ENV : "--logon";
        }

        /** 多行取值会拼出多行脚本：两种来源共用这一条校验（见 {@code call()}）。 */
        boolean hasLineBreak() {
            return value.contains("\n") || value.contains("\r");
        }
    }

    /**
     * {@code dbcli … --daemon true --pidfile p}：拉起后台副本并等它把 pidfile 写出来。
     *
     * <p>父进程在这里**立即返回**（脚本在副本里跑）：打印的 pid 取自副本自己写的 pidfile，
     * 而不是 {@code cmd start}/{@code nohup} 那个中间 shell 的 pid。</p>
     *
     * @param stdinScript stdin 管道形态下的脚本文本（null 表示脚本来自 {@code --execute <file>}）
     * @return 已拉起 → 0；开发模式（不是从 jar 启动，无法脱离当前进程）→ null 表示"当前台继续跑"
     */
    private Integer startDaemon(String stdinScript, PrintWriter out, PrintWriter err) {
        AppDaemon.ParsedArguments parsed;
        try {
            // 保留选项的**原始顺序**：后台副本的命令行就是"用户写的这一份 + --daemon false"，
            // 不另拼一套（拼两套必然有一天不一致）
            parsed = AppDaemon.parse(spec.commandLine().getParseResult().originalArgs()
                    .toArray(new String[0]));
        } catch (IllegalArgumentException badArguments) {
            err.println(badArguments.getMessage());
            err.flush();
            return CliDaemon.EXIT_USAGE;
        }

        List<AppDaemon.Option> options = parsed.options();
        Path tempScript = null;
        if (stdinScript != null) {
            // 管道里的字节只能被读一次：父进程已经读进内存了，副本再去读只会拿到 EOF（静默跑空脚本）。
            // 因此把它落成一个临时脚本文件，让副本按 --execute <临时文件> 跑，并由副本跑完自己删
            // （管道形态下"用户没写过 --execute"，所以这里可能要新增这个选项）。
            try {
                tempScript = Files.createTempFile("dbcli-daemon-", ".sql");
                Files.writeString(tempScript, stdinScript, StandardCharsets.UTF_8);
            } catch (IOException cannotMaterialize) {
                err.println(CliDaemon.cannotStart(
                        "cannot materialize the stdin script: " + messageOf(cannotMaterialize)));
                err.flush();
                return CliDaemon.EXIT_ERROR;
            }
            options = withDaemonScriptTemp(options, tempScript);
        }

        Path pidFilePath = resolvePidFile(pidFile);
        try {
            CliDaemon.StartResult started = CliDaemon.startInBackground(Cli.class, options,
                    logFile, pidFile, pidFilePath);
            if (!started.background()) {
                // 开发模式：AppDaemon 已经打了提示，这里继续前台运行（--pidfile 仍会被写）。
                // 没有副本去消费那个临时脚本，所以由本进程删掉（否则等于每跑一次漏一个临时文件）。
                deleteQuietly(tempScript);
                return null;
            }
            if (started.pid() == null) {
                err.println(CliDaemon.pidFileNotWritten(pidFile));
                err.flush();
                return CliDaemon.EXIT_ERROR;
            }
            out.println(CliDaemon.started(started.pid()));
            out.flush();
            return 0;
        } catch (Exception startFailed) {
            err.println(CliDaemon.cannotStart(messageOf(startFailed)));
            err.flush();
            return CliDaemon.EXIT_ERROR;
        }
    }

    /**
     * 把副本的命令行替换为"跑这个临时脚本，跑完删掉它"。
     *
     * <p>{@code --execute} 已经存在时只换它的取值（位置不变），不存在时追加一对
     * （管道形态就是这样：用户没有写过 {@code --execute}，副本必须被明确告知脚本在哪）。</p>
     */
    static List<AppDaemon.Option> withDaemonScriptTemp(List<AppDaemon.Option> options,
                                                       Path tempScript) {
        List<AppDaemon.Option> rewritten = new ArrayList<>(options.size() + 2);
        boolean executeReplaced = false;
        for (AppDaemon.Option option : options) {
            if ("execute".equalsIgnoreCase(option.name())) {
                rewritten.add(new AppDaemon.Option(option.name(), tempScript.toString()));
                executeReplaced = true;
            } else {
                rewritten.add(option);
            }
        }
        if (!executeReplaced) {
            rewritten.add(new AppDaemon.Option("execute", tempScript.toString()));
        }
        rewritten.add(new AppDaemon.Option("daemon-script-temp", null));
        return rewritten;
    }

    /** 删文件但不报错（临时文件的收尾不该改变结论）。 */
    private static void deleteQuietly(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // 临时目录里的文件删不掉不影响结论（下次系统清理）
        }
    }

    /** {@code --pidfile} 的相对路径基准是**进程当前目录**（控制面文件，不跟脚本走）。 */
    private static Path resolvePidFile(String pidFile) {
        return resolve(Path.of("").toAbsolutePath(), pidFile);
    }

    /**
     * 收尾：停 tee（保证 log 就是"这次运行的全部数据输出"），然后按 {@code --ref} 的三种情形收口：
     * 没有 ref → 什么都不做；ref 不存在 → **待录制**（review + 一条 copy 命令）；
     * ref 存在 → 比对（严格口径 + 脚本里声明的 mask/skip），不一致时给"重录"提示。
     *
     * <p>退出码规则：脚本自己的退出码优先；脚本为 0 而比对不一致时给 1（与 {@code _COMPARE} 失败一致）；
     * 待录制给 0（第一次运行不能红，否则循环转不起来）——**除非**脚本里写了
     * {@code _SET REFMISSING FAIL}：那时缺 ref 按失败处理（CI 用它堵"忘了提交 ref"的假绿）。
     * stdout 全程不受影响。</p>
     */
    private int finish(int runCode, ScriptOutput scriptOutput, String scriptName,
                       Path actualOutputFile, Path referenceFile, Path reportDirectory,
                       ScriptContext context, PrintWriter err) {
        scriptOutput.stopTee();
        if (referenceFile == null) {
            return runCode;
        }
        if (!Files.isRegularFile(referenceFile)) {
            if (runCode != 0) {
                // 把一次失败运行的半份输出固化成 ref，比不录制更糟
                err.println("Reference not recorded: the script failed (exit code " + runCode + ").");
                err.flush();
                return runCode;
            }
            if (context.refMissingFails()) {
                // CI 模式：缺 ref 就是失败（但 log 仍然写出来，方便 review 后录制）
                err.println("Reference missing [" + referenceFile
                        + "]: _SET REFMISSING FAIL" + (actualOutputFile == null
                        ? "." : "; review the run log at [" + actualOutputFile + "]."));
                err.flush();
                return 1;
            }
            reportPending(referenceFile, actualOutputFile, err);
            return 0;
        }
        try {
            ReferenceReport.Comparison comparison = new ReferenceReport(scriptName, actualOutputFile,
                    referenceFile, reportDirectory, context.dispatcher().compareRules()).write();
            if (comparison.identical()) {
                return runCode;
            }
            // 差异明细已经落在 <ref>.dif；这里只给"下一步"：ref 只能由人 review 后覆盖
            err.println("Compare failed: " + referenceFile);
            if (actualOutputFile != null) {
                err.println("hint: if this change is expected, re-record:");
                err.println("    " + copyCommand(actualOutputFile, referenceFile));
            }
            err.flush();
            return runCode == 0 ? 1 : runCode;
        } catch (IOException reportFailed) {
            err.println("Cannot write the reference report for [" + referenceFile + "]: "
                    + messageOf(reportFailed));
            err.flush();
            return 1;
        }
    }

    /** 待录制：把"review 哪里、怎么定稿"说到可以直接复制执行。 */
    private static void reportPending(Path referenceFile, Path actualOutputFile, PrintWriter err) {
        err.println("Reference pending [" + referenceFile + "].");
        if (actualOutputFile != null) {
            err.println("Review [" + actualOutputFile + "]; if it is correct, copy it to ["
                    + referenceFile + "]:");
            err.println("    " + copyCommand(actualOutputFile, referenceFile));
        }
        err.flush();
    }

    /** 提示里用的复制命令（只打印，不执行）：Windows 用 copy，其它用 cp。 */
    private static String copyCommand(Path source, Path target) {
        return OSUtil.isWindows()
                ? "copy \"" + source + "\" \"" + target + "\""
                : "cp '" + source + "' '" + target + "'";
    }

    /** {@code --ref} 隐含的 log：脚本旁边、脚本名去扩展名 + {@code .log}。 */
    private static Path defaultRunLog(Path scriptFile) {
        String name = scriptFile.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        Path parent = scriptFile.getParent();
        Path log = parent == null ? Path.of(base + ".log") : parent.resolve(base + ".log");
        return log.toAbsolutePath().normalize();
    }

    /** 相对路径按工作目录解析（与脚本、{@code --profile}、{@code --logfile} 同一条规则）。 */
    private static Path resolve(Path workingDirectory, String path) {
        Path file = Path.of(path);
        return file.isAbsolute() ? file.normalize() : workingDirectory.resolve(file).normalize();
    }

    /**
     * 进入交互式控制台。
     *
     * <p>取行来源：注入了就用注入的（测试；所有权属于调用方，不关闭），否则建一个 JLine 终端
     * （由本方法负责关闭）。</p>
     */
    private int runConsole(ScriptRunner runner, ScriptContext context, PrintWriter err) {
        if (lineSource != null) {
            return new InteractiveConsole(runner, context, lineSource, err, noLogo).run();
        }
        try (LineSource jline = JLineLineSource.system()) {
            return new InteractiveConsole(runner, context, jline, err, noLogo).run();
        } catch (IOException cannotStart) {
            err.println("Cannot start the interactive console: " + messageOf(cannotStart));
            err.flush();
            return 1;
        }
    }

    /**
     * 按给定顺序执行 {@code --profile <script>}（在主脚本/控制台之前）。
     *
     * <p>任一个 profile 失败（含 {@code _EXIT}）就**不再继续**：profile 是"环境准备"，
     * 准备失败还往下跑只会把错误放大成更难解释的失败。</p>
     *
     * @return 0 表示全部成功；否则是应当作为进程退出码返回的值
     */
    private int runProfiles(ScriptRunner runner, PrintWriter err, Path workingDirectory) {
        for (String profile : profiles) {
            Path file = Path.of(profile);
            Path resolved = file.isAbsolute() ? file.normalize() : workingDirectory.resolve(file).normalize();
            if (!Files.isRegularFile(resolved)) {
                err.println("Profile script [" + profile + "] does not exist.");
                err.flush();
                return 1;
            }
            int code = runner.runFile(resolved, List.of());
            if (code != 0) {
                return code;
            }
        }
        return 0;
    }

    /** {@code --var NAME=VALUE}（可重复）→ 变量表；格式不对给 picocli 的参数错误（stderr + 退出 2）。 */
    private Map<String, String> parseVariables() {
        Map<String, String> table = new LinkedHashMap<>();
        for (String variable : variables) {
            int separator = variable.indexOf('=');
            if (separator <= 0) {
                throw new CommandLine.ParameterException(spec.commandLine(),
                        "Invalid --var [" + variable + "]: expected NAME=VALUE.");
            }
            table.put(variable.substring(0, separator), variable.substring(separator + 1));
        }
        return table;
    }

    /**
     * 非交互 stdin 且**已经有内容**时按脚本执行（{@code type a.sql | dbcli}）。
     *
     * <p>为什么要用"轮询 + 超时"来探测，而不是直接读或查 {@code available()}：</p>
     * <ul>
     *   <li>直接读会在交互终端上**挂住**，而"无参数时打印用法帮助"是既有行为（{@code CliSmokeTest} 锁着）；</li>
     *   <li>{@code available()} 在 Windows 的控制台/某些管道句柄上实测要**数秒**才返回
     *       （本机 surefire 下 8.7 秒），会让"跑个帮助"变成等好几秒；</li>
     *   <li>因此在有限窗口内轮询 {@code available()}：有数据就继续读完（管道形态）；
     *       没有数据/超时 → 视为没有脚本。既不阻塞也不留线程。</li>
     * </ul>
     *
     * @return 脚本文本；"没有脚本"返回 null（并保持 {@link #stdinError} 为 null）
     */
    private String readStdinIfAvailable() {
        if (System.console() != null) {
            // 交互式终端：不把键盘输入当脚本（无参数时应该进控制台）
            return null;
        }
        if (!stdinHasData()) {
            return null;
        }
        try {
            return decodeStdin(stdin.readAllBytes());
        } catch (IOException readFailed) {
            reportStdinError("Cannot read the script from stdin: " + messageOf(readFailed));
            return null;
        }
    }

    /**
     * 在有限窗口内轮询"stdin 是否已有数据"。
     *
     * <p><b>为什么不起一个后台线程去阻塞读</b>：{@code System.in} 的阻塞读**无法被中断**
     * （{@code FileInputStream} 的 native 读不响应 interrupt）。用"守护线程读首字节"的写法会让该线程
     * 永久挂在 {@code read} 上：测试 JVM（surefire fork）里 stdin 是永不 EOF 的管道，于是每个进程都留下一条
     * 卡住的线程，surefire 还会因此判定 fork 退出超时而写 dump 并强杀。轮询 {@code available()}
     * 既不阻塞也不留线程，代价是"stdin 已打开但暂无数据"时最多等一个窗口（{@value #STDIN_PROBE_TIMEOUT_MILLIS} 毫秒）。</p>
     */
    private boolean stdinHasData() {
        long deadline = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(STDIN_PROBE_TIMEOUT_MILLIS);
        while (System.nanoTime() < deadline) {
            try {
                if (stdin.available() > 0) {
                    return true;
                }
            } catch (IOException unavailable) {
                return false;
            }
            try {
                Thread.sleep(STDIN_POLL_INTERVAL_MILLIS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /** 阻塞读 stdin（{@code --execute -} 是显式要求，等 EOF 是正确行为）。 */
    private String readAllStdin() {
        try {
            return decodeStdin(stdin.readAllBytes());
        } catch (IOException readFailed) {
            reportStdinError("Cannot read the script from stdin: " + readFailed.getMessage());
            return null;
        }
    }

    /** 严格 UTF-8 解码；失败时报可读错误并返回 null。 */
    private String decodeStdin(byte[] bytes) {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException notUtf8) {
            reportStdinError("Cannot read the script from stdin: dbcli only supports UTF-8: "
                    + notUtf8.getMessage());
            return null;
        }
    }

    private void reportStdinError(String message) {
        stdinError = message;
        spec.commandLine().getErr().println(message);
        spec.commandLine().getErr().flush();
    }

    private static String messageOf(Throwable failure) {
        String message = failure == null ? null : failure.getMessage();
        return message == null || message.isBlank() ? String.valueOf(failure) : message;
    }
}
