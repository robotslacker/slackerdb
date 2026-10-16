package org.slackerdb.dbcli;

import org.slackerdb.common.utils.AppDaemon;
import org.slackerdb.dbcli.daemon.CliDaemon;
import org.slackerdb.dbcli.daemon.PidFile;
import org.slackerdb.dbcli.engine.ScriptContext;
import org.slackerdb.dbcli.engine.ScriptOutput;
import org.slackerdb.dbcli.engine.ScriptRunner;
import org.slackerdb.dbcli.engine.VariableExpressionException;
import org.slackerdb.dbcli.engine.VariableResolver;
import org.slackerdb.dbcli.repl.InteractiveConsole;
import org.slackerdb.dbcli.repl.JLineLineSource;
import org.slackerdb.dbcli.repl.LineSource;
import org.slackerdb.dbcli.report.ReferenceReport;
import org.slackerdb.dbcli.report.StatementLog;
import org.slackerdb.dbcli.selftest.SelfTest;
import org.slackerdb.dbcli.sql.JdbcSqlExecutor;
import org.slackerdb.dbcli.sql.SqlExecutor;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

import java.io.ByteArrayOutputStream;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * dbcli 顶层命令：参数解析 + **批处理入口**（{@code --execute} / stdin 管道）。
 *
 * <p><b>为什么没有配置文件</b>：dbcli 只用项目自带的 {@code org.slackerdb.jdbc.Driver}，
 * 没有"多数据库驱动注册表"（每个库的 jar 名、驱动类、URL 模板）可配，因此不引入配置文件；
 * 字符集/超时/输出格式这些运行期选项走命令行参数与脚本内的 {@code _SET}，
 * 避免"配置散落在文件里"这种命令行工具不该有的行为。</p>
 *
 * <p>为什么用 picocli：需要自动 help、类型校验、可重复选项、子命令这几项能力。
 * 本仓原有的 {@code AppDaemon.parse} 只支持 {@code --k v} 且"第二个位置参数直接抛异常"
 * （common/.../AppDaemon.java:112-115），无法承载 {@code dbcli --execute x.sql --var a=1} 这类形态，
 * 因此参数解析独立用 picocli；{@code AppDaemon} 负责守护进程那部分职责
 * （取值解析、子进程命令行拼装、拉起后台副本），两边的取值规则只有一份实现。</p>
 *
 * <h2>本阶段的运行形态</h2>
 * <ul>
 *   <li>{@code dbcli}（无参数、stdin 是交互式终端）：进入 <b>JLine 交互式控制台</b>；
 *       输入就是脚本行，逐行喂给 {@code engine.ScriptRunner}（与批处理同一条执行路径）；</li>
 *   <li>{@code dbcli --interactive}：**强制**进入交互式控制台，不看 {@code System.console()} 的判定，
 *       也**不**把 stdin 当脚本读取。于是 {@code type cmds.txt | dbcli --interactive} 能在没有 TTY 的
 *       环境（CI、IDE 控制台、mintty/Git Bash、重定向）里跑**真实**的控制台主循环
 *       （JLine 真的 {@code LineReader}，无终端时退化成 dumb 终端）；</li>
 *   <li>{@code dbcli --execute a.sql [--profile p.sql] [--var k=v] [--logon user@jdbc:…] [--logfile x.log] [--silent]}：
 *       跑完脚本退出，<b>脚本退出码就是进程退出码</b>（§3.7）；</li>
 *   <li>{@code dbcli --execute -}：从 stdin 读脚本（管道形态）；不带 {@code --execute} 但 stdin
 *       <b>非交互且有内容</b>时也按脚本执行（{@code type a.sql | dbcli}）；</li>
 *   <li>{@code dbcli --selftest}：跑内建自检（默认不碰数据库）；</li>
 *   <li>{@code dbcli start --execute soak.sql --daemon true --pidfile p}：把脚本放到后台跑，
 *       父进程立即返回并打印副本的 pid；{@code dbcli status|stop --pidfile p} 按 pidfile 查活/停掉
 *       （见 {@link CliDaemon}，文案与退出码见 docs/dbcli-design.md §3.3.1）；</li>
 *   <li>{@code --profile} 在主脚本/控制台<b>之前</b>执行（可重复，按给定顺序），
 *       它设置的变量与打开的连接对后续可见；</li>
 *   <li>{@code --logfile} 记"每条语句一行"的执行日志（数据仍只走 stdout）；</li>
 *   <li>无参数但 stdin 不是终端且没有内容时：打印用法帮助并退出 0（{@code --help} 也走这条）；</li>
 *   <li>工作目录：{@code --execute <file>} 时是该脚本所在目录（脚本里的相对路径都以它为基准），
 *       stdin 与控制台形态下是进程当前目录；{@code --pidfile} **不受**这条影响（它按进程当前目录解析）。</li>
 * </ul>
 *
 * <p><b>怎么判断"stdin 是交互式终端"</b>：用 {@code System.console() != null}（与既有实现一致），
 * 或用 {@code --interactive} 显式要求。已知边界：某些 Windows 终端（mintty / Git Bash）与 IDE 控制台里
 * {@code System.console()} 返回 null，这时 dbcli 会按"非交互"处理（stdin 没有内容就打印帮助）——
 * 要进控制台可在真正支持控制台的终端里跑，加 {@code --interactive} 强制进入，或用
 * {@link #setLineSource(LineSource)} 注入取行来源（测试与嵌入即走这条路）。</p>
 */
@Command(
        name = "dbcli",
        header = "SlackerDB command line client (interactive console + batch script runner).",
        description = "Interactive console, batch script runner (SQL + commands + assertions) and "
                + "file comparer for SlackerDB.",
        footer = {
                "",
                "Run without --execute and with an interactive stdin to start the console;",
                "use --interactive to force the console when stdin is not a terminal.",
                "",
                "Documentation:",
                "  dbcli/README.adoc, dbcli/README-CN.adoc  user manual (English / Chinese)",
                "  docs/dbcli-design.md                    design and status (Chinese)",
                "  docs/dbcli-compare-spec.md              _COMPARE behaviour specification"
        },
        mixinStandardHelpOptions = true,
        versionProvider = CliVersionProvider.class,
        sortOptions = false
)
public class Cli implements Callable<Integer> {

    /** 探测"stdin 里有没有脚本"的最长等待；超时就当作没有（见 {@link #readStdinIfAvailable()}）。 */
    private static final long STDIN_PROBE_TIMEOUT_MILLIS = 1500;

    /** 轮询 stdin 的间隔（不阻塞、不起线程）。 */
    private static final long STDIN_POLL_INTERVAL_MILLIS = 20;

    /** 子命令：跑脚本（可后台）。与 {@code CliDaemon.SUB_COMMAND_START} 同一个词。 */
    private static final String START_SUB_COMMAND = "start";

    /** 子命令：按 pidfile 查活。 */
    private static final String STATUS_SUB_COMMAND = "status";

    /** 子命令：按 pidfile 停掉。 */
    private static final String STOP_SUB_COMMAND = "stop";

    /** 进入交互式控制台时不打印横幅（横幅走 stderr）。 */
    @Option(
            names = "--nologo",
            description = "Do not print the startup banner when the interactive console starts."
    )
    private boolean noLogo;

    /**
     * 强制进入交互式控制台：**忽略** {@code System.console()} 的判定，也不把 stdin 当脚本读。
     *
     * <p>存在的理由：本机与 CI 都没有交互式 TTY，于是"控制台主循环"这条路径实际上测不到。
     * 有了这个开关，{@code type cmds.txt | dbcli --interactive} 就能在无 TTY 的环境里真跑一遍
     * 控制台（JLine 真的 {@code LineReader}；没有终端时 JLine 退化成 dumb 终端）。
     * 与 {@code --execute} 互斥（一个说"跑脚本"，一个说"进控制台"），同时给出是参数错误（退出码 2）。</p>
     */
    @Option(
            names = "--interactive",
            description = "Force the interactive console even when stdin is not a terminal "
                    + "(stdin is then read as console input, not as a script); cannot be combined with --execute."
    )
    private boolean interactive;

    /** 批处理脚本；{@code -} 表示从 stdin 读。 */
    @Option(
            names = "--execute",
            paramLabel = "<script>",
            description = "Run the script file and exit; use '-' to read the script from stdin."
    )
    private String execute;

    /** 启动时连接（{@code user@jdbc:slackerdb://host:port/service}，口令形态也接受）。 */
    @Option(
            names = "--logon",
            paramLabel = "<user@jdbc:slackerdb://host:port/db>",
            description = "Connect before running the script (the server has no authentication yet)."
    )
    private String logon;

    /**
     * 变量（可重复）。
     *
     * <p>注意 {@code $${name}}：picocli 会把帮助文本里的 {@code ${...}} 当**变量**插值
     * （不转义就被替换成 null），双写美元符才是显示一个真实的 {@code ${name}}。</p>
     */
    @Option(
            names = "--var",
            paramLabel = "NAME=VALUE",
            description = "Define a script variable; repeatable. Used by {{name}} / $${name}."
    )
    private List<String> variables = new ArrayList<>();

    /** 命令/变量映射文件（{@code #.<正则>:} … {@code #.} 段格式）。 */
    @Option(
            names = "--commandmap",
            paramLabel = "<file>",
            description = "Load map rules used by {{name}} / $${name} substitution."
    )
    private String commandMap;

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
     * 语句级执行日志（见 {@code report.StatementLog} 的列定义）。
     *
     * <p>相对路径按**工作目录**解析（与脚本里的相对路径、{@code --commandmap} 同一条规则）。</p>
     */
    @Option(
            names = "--logfile",
            paramLabel = "<file>",
            description = "Write a statement level execution log (TSV) to <file>; stdout keeps only data."
    )
    private String logFile;

    /**
     * 是否在日志里记每条语句的耗时（最后一列）。
     *
     * <p>{@code --logfile-timing=false} 把该列固定写成 {@code -}：耗时是日志里唯一天然变化的列，
     * 关掉之后"同一脚本两种跑法（批处理 / 控制台）的日志内容"可以逐字节比对（§7.2 第 4 条）。</p>
     *
     * <p>为什么用"显式取值"而不是 picocli 的 {@code negatable}/{@code --no-...} 开关：
     * 旗标 + {@code defaultValue="true"} 在 picocli 里是 *取反* 语义
     * （写 {@code --logfile-timing} 反而得到 false，写 {@code --no-logfile-timing} 得到 true），
     * 与直觉相反且难以解释；显式 {@code =true|false} 没有这种歧义。</p>
     */
    @Option(
            names = "--logfile-timing",
            arity = "1",
            paramLabel = "true|false",
            defaultValue = "true",
            description = "Include the per statement elapsed time (last log column); "
                    + "use --logfile-timing=false for byte comparable logs. Default: ${DEFAULT-VALUE}."
    )
    private boolean logFileTiming;

    /**
     * golden 比对：{@code --execute} 结束后把这次运行真实的 stdout 与参考文件比一遍，
     * 并在参考文件旁边写 {@code .suc} / {@code .dif} / {@code .rpt}（见 {@link ReferenceReport}）。
     *
     * <p>与 {@code _COMPARE} 不同，这条路径**固定用严格选项**（大小写敏感、不 trim、不开 mask/skip），
     * 理由见 {@link ReferenceReport} 的类注释：golden 比对不能"帮输出抹平差异"。</p>
     */
    @Option(
            names = "--reference",
            paramLabel = "<file>",
            description = "Compare the script output with this golden file and write "
                    + ".suc/.dif/.rpt next to it; mismatch exits with 1."
    )
    private String reference;

    /**
     * 启动脚本（可重复，按给定顺序）：在主脚本/控制台**之前**执行。
     *
     * <p>用途是统一的初始化：{@code _connect}、{@code _SET}、{@code _LOAD MAP} 写在 profile 里，
     * 后续脚本与控制台直接可见（同一个 {@code ScriptContext}）。</p>
     */
    @Option(
            names = "--profile",
            paramLabel = "<script>",
            description = "Run this script before the main script / console; repeatable."
    )
    private List<String> profiles = new ArrayList<>();

    /** 内建自检（默认不碰数据库；同时给 {@code --logon} 时追加一项真实连接与查询）。 */
    @Option(
            names = "--selftest",
            description = "Run the built-in self test and exit (hermetic unless --logon is given)."
    )
    private boolean selfTest;

    /**
     * 子命令：{@code start}（跑脚本，可后台）/ {@code stop} / {@code status}。
     *
     * <p>为什么不给每个子命令单独建 picocli 子命令树：三个子命令用的是**同一套选项**
     * （{@code --execute/--logfile/--daemon/--pidfile/…}），拆成三份命令会让选项表要么重复三遍、
     * 要么靠继承机制隐式共享 —— 两者都比"一个可选的位置参数 + 一次分派"更难读。</p>
     */
    @Parameters(
            index = "0",
            arity = "0..1",
            paramLabel = "start|stop|status",
            description = "Subcommand: 'start' runs the script (optionally in the background with "
                    + "--daemon), 'status'/'stop' work on the --pidfile of a running dbcli."
    )
    private String subCommand;

    /**
     * 转后台运行：{@code --daemon true|false}，裸写 {@code --daemon} 等价于 true。
     *
     * <p>取值判定交给 {@code AppDaemon.parseDaemonFlag}（写错直接报错，不静默当前台运行）；
     * 只有 {@code start} 接受它，且必须与 {@code --execute <file>}/stdin 管道一起用（见 §3.3.1）。</p>
     */
    @Option(
            names = "--daemon",
            arity = "0..1",
            fallbackValue = "true",
            paramLabel = "true|false",
            description = "Run the script in the background (start only): true|false; a bare --daemon "
                    + "means true. Requires --pidfile. Default: false."
    )
    private String daemon;

    /**
     * pidfile：{@code status}/{@code stop} 用它找到那个进程；{@code start} 用它报出自己的 pid。
     *
     * <p>相对路径按**进程当前目录**解析（与 {@code --logfile} 那条"按工作目录/脚本目录"的规则不同：
     * pidfile 是控制面文件，不该随脚本位置变化）。</p>
     */
    @Option(
            names = "--pidfile",
            paramLabel = "<file>",
            description = "PID file used by start/stop/status. Relative paths are resolved against the "
                    + "process working directory."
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
     * （M1 验收第 4 条要求控制台与批处理行为一致，这条注入点是验证手段）。</p>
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

        // ------------------------------------------------ 子命令与守护进程参数
        // 拼错的子命令给可读错误，而不是静默退回"无参数打印帮助"（那样错在哪都看不出来）
        if (subCommand != null && !isSubCommand(START_SUB_COMMAND)
                && !isSubCommand(STATUS_SUB_COMMAND) && !isSubCommand(STOP_SUB_COMMAND)) {
            err.println("Unknown subcommand [" + subCommand + "]. Supported: start, stop, status.");
            err.flush();
            return CliDaemon.EXIT_USAGE;
        }

        AppDaemon.DaemonIntent daemonIntent;
        try {
            // 取值判定走 AppDaemon：--daemon maybe 这类**直接报错**，不静默当前台运行
            daemonIntent = CliDaemon.intent(daemon);
        } catch (IllegalArgumentException invalidDaemon) {
            err.println(invalidDaemon.getMessage());
            err.flush();
            return CliDaemon.EXIT_USAGE;
        }
        // 只有 start 允许后台。AppDaemon 的默认处置是"警告一句后当前台跑"，而 dbcli 的 status/stop
        // 是控制面命令：静默降级会让人以为后台真起了，因此这里升级成参数错误。
        if (daemonIntent.requested() && !isSubCommand(START_SUB_COMMAND)) {
            err.println(CliDaemon.ONLY_START);
            err.flush();
            return CliDaemon.EXIT_USAGE;
        }
        // 后台进程必须能被找到：没给 --pidfile 就没有 status/stop 可用
        if (daemonIntent.requested() && (pidFile == null || pidFile.isBlank())) {
            err.println(CliDaemon.MISSING_PIDFILE);
            err.flush();
            return CliDaemon.EXIT_USAGE;
        }
        boolean daemonMode = CliDaemon.requestedFor(subCommand, daemonIntent);

        // stop/status 是控制面：不跑脚本，只按 pidfile 查活/停止
        if (isSubCommand(STATUS_SUB_COMMAND) || isSubCommand(STOP_SUB_COMMAND)) {
            if (pidFile == null || pidFile.isBlank()) {
                // 没有 pidfile 就无从下手：先报参数错误，不要把一个 null 交给路径解析（那是 NPE）
                err.println(CliDaemon.MISSING_PIDFILE);
                err.flush();
                return CliDaemon.EXIT_USAGE;
            }
            Path pidFilePath = resolvePidFile(pidFile);
            return isSubCommand(STATUS_SUB_COMMAND)
                    ? CliDaemon.status(out, err, pidFile, pidFilePath)
                    : CliDaemon.stop(out, err, pidFile, pidFilePath);
        }

        if (selfTest) {
            // 自检是一条独立的运行形态：不跑脚本、不读 stdin（--logon 是它唯一的可选输入）
            return SelfTest.run(out, logon);
        }

        // --interactive 与 --execute 说的是两件事（进控制台 / 跑脚本）：同时给出是参数错误，
        // 而不是"静默挑一个"——那会让人以为自己的脚本跑了（或以为进了控制台）
        if (interactive && execute != null) {
            err.println("--interactive cannot be combined with --execute.");
            err.flush();
            return CliDaemon.EXIT_USAGE;
        }

        String stdinScript = null;
        if ("-".equals(execute)) {
            stdinScript = readAllStdin();
            if (stdinScript == null) {
                return 1;
            }
        } else if (execute == null && lineSource == null && !interactive) {
            // --interactive 下**不探测 stdin**：管道里的字节是控制台的输入，不是脚本
            stdinScript = readStdinIfAvailable();
            if (stdinScript == null && stdinError != null) {
                return 1;
            }
        }

        boolean consoleMode = execute == null && stdinScript == null
                && (lineSource != null || interactive || System.console() != null);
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
            // --pidfile 照旧会写，这样"起不来后台"时使用者仍然拿得到 status/stop
        }

        // 工作目录 = 脚本所在目录（脚本里的相对路径都以它为准）；stdin 与控制台用进程当前目录
        Path workingDirectory = scriptFile == null || scriptFile.getParent() == null
                ? Path.of("").toAbsolutePath() : scriptFile.getParent();

        // --reference：先确认参考文件在（早失败），再准备 stdout 的 tee 文件
        Path referenceFile = reference == null ? null : resolve(workingDirectory, reference);
        Path actualOutputFile = null;
        if (referenceFile != null) {
            if (!Files.isRegularFile(referenceFile)) {
                err.println("Reference file [" + reference + "] does not exist.");
                err.flush();
                return 1;
            }
            try {
                actualOutputFile = Files.createTempFile("dbcli-reference-", ".out");
            } catch (IOException tempFailed) {
                err.println("Cannot create the temporary output file for --reference: "
                        + messageOf(tempFailed));
                err.flush();
                return 1;
            }
        }

        VariableResolver resolver = new VariableResolver(variableTable);
        if (commandMap != null) {
            try {
                Path mapFile = Path.of(commandMap);
                resolver.addCommandMapFile(mapFile.isAbsolute()
                        ? mapFile.normalize() : workingDirectory.resolve(mapFile).normalize());
            } catch (VariableExpressionException mapFailed) {
                err.println(mapFailed.getMessage());
                err.flush();
                return 1;
            }
        }

        StatementLog statementLog;
        try {
            statementLog = logFile == null
                    ? StatementLog.disabled()
                    : StatementLog.open(resolveLogFile(workingDirectory), logFileTiming);
        } catch (IOException logFailed) {
            err.println("Cannot write the log file [" + logFile + "]: " + logFailed.getMessage());
            err.flush();
            return 1;
        }

        // --pidfile：真正在跑脚本的进程把自己的 pid 写进去（后台副本就是靠这一步被 status/stop 找到）。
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

        // 日志也作为资源列出：即使后面的执行层/上下文构造失败，也不会漏关文件（StatementLog.close 幂等）
        try (statementLog;
             SqlExecutor executor = new JdbcSqlExecutor();
             ScriptOutput scriptOutput = new ScriptOutput(out, err, silent);
             ScriptContext context = new ScriptContext(executor, scriptOutput,
                     resolver, workingDirectory, statementLog)) {
            if (actualOutputFile != null) {
                // tee 只镜像 stdout 的数据/状态行，不改动 stdout 的任何字节（见 ScriptOutput 的类注释）
                try {
                    scriptOutput.startTee(actualOutputFile);
                } catch (IOException teeFailed) {
                    err.println("Cannot write the reference output file [" + actualOutputFile + "]: "
                            + messageOf(teeFailed));
                    err.flush();
                    return 1;
                }
            }
            String scriptName = scriptFile != null
                    ? scriptFile.getFileName().toString()
                    : (stdinScript != null ? "<stdin>" : "<console>");
            ScriptRunner runner = new ScriptRunner(context);
            if (logon != null) {
                if (logon.contains("\n") || logon.contains("\r")) {
                    err.println("Invalid --logon value: it must be a single line.");
                    err.flush();
                    return 1;
                }
                // --logon 就是一行 `_connect`：复用同一条分派/报错路径，退出码语义也一致
                int connectCode = runner.runText("_connect " + logon, "<logon>", List.of());
                if (connectCode != 0) {
                    return finish(connectCode, scriptOutput, scriptName, actualOutputFile,
                            referenceFile, err);
                }
            }
            int profileCode = runProfiles(runner, err, workingDirectory);
            if (profileCode != 0) {
                return finish(profileCode, scriptOutput, scriptName, actualOutputFile, referenceFile, err);
            }
            if (context.exitRequested()) {
                // profile 里的 _EXIT/_QUIT 是"整次运行到此为止"（与控制台/批处理同一语义）
                return finish(context.finalExitCode(), scriptOutput, scriptName, actualOutputFile,
                        referenceFile, err);
            }
            int runCode;
            if (consoleMode) {
                runCode = runConsole(runner, context, err);
            } else if (scriptFile != null) {
                runCode = runner.runFile(scriptFile, List.of());
            } else {
                runCode = runner.runText(stdinScript, "<stdin>", List.of());
            }
            return finish(runCode, scriptOutput, scriptName, actualOutputFile, referenceFile, err);
        } finally {
            // --reference 的中间文件是本次运行的临时产物：无论走哪条返回路径都不留垃圾
            if (actualOutputFile != null) {
                try {
                    Files.deleteIfExists(actualOutputFile);
                } catch (IOException ignored) {
                    // 临时目录里的文件删不掉不影响结论（下次系统清理）
                }
            }
            // pidfile 同理：正常/异常退出都尽力清理（被强杀时没机会走到这里，由 stop 负责删）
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
     * {@code dbcli start … --daemon true --pidfile p}：拉起后台副本并等它把 pidfile 写出来。
     *
     * <p>父进程在这里**立即返回**（脚本在副本里跑）：打印的 pid 取自副本自己写的 pidfile，
     * 而不是 {@code cmd start}/{@code nohup} 那个中间 shell 的 pid（拿错 pid 会误导 stop）。</p>
     *
     * @param stdinScript stdin 管道形态下的脚本文本（null 表示脚本来自 {@code --execute <file>}）
     * @return 已拉起 → 0；开发模式（不是从 jar 启动，无法脱离当前进程）→ null 表示"当前台继续跑"
     */
    private Integer startDaemon(String stdinScript, PrintWriter out, PrintWriter err) {
        AppDaemon.ParsedArguments parsed;
        try {
            // 保留选项的**原始顺序**：后台副本的命令行就是"用户写的这一份 + --daemon false + start"，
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
     * 把副本的命令行改成"跑这个临时脚本，跑完删掉它"。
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

    /** 当前子命令是否是给定的那个（{@code null} 表示"没有子命令"，此时一律 false）。 */
    private boolean isSubCommand(String expected) {
        return subCommand != null && expected.equalsIgnoreCase(subCommand);
    }

    /**
     * 收尾：先把 stdout 的字节落盘，必要时做 {@code --reference} 的 golden 比对，再定最终退出码。
     *
     * <p>退出码规则（§3.7 + {@code --reference} 的约定）：脚本自己的退出码优先；脚本退出码为 0
     * 而 golden 比对不一致时给 **1**（与 {@code _COMPARE} 失败一致）；两种情况的 stdout 都不受影响。</p>
     */
    private int finish(int runCode, ScriptOutput scriptOutput, String scriptName,
                       Path actualOutputFile, Path referenceFile, PrintWriter err) {
        if (referenceFile == null) {
            return runCode;
        }
        // tee 是行缓冲并逐行 flush 的，但收尾前显式停掉，保证比对读到的就是"这次运行的全部 stdout"
        scriptOutput.stopTee();
        try {
            ReferenceReport.Comparison comparison =
                    new ReferenceReport(scriptName, actualOutputFile, referenceFile).write();
            if (!comparison.identical() && runCode == 0) {
                return 1;
            }
            return runCode;
        } catch (IOException reportFailed) {
            err.println("Cannot write the reference report for [" + referenceFile + "]: "
                    + messageOf(reportFailed));
            err.flush();
            return 1;
        }
    }

    /** 相对路径按工作目录解析（与脚本、{@code --commandmap}、{@code --logfile} 同一条规则）。 */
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

    /** {@code --logfile} 的相对路径基准是工作目录（与脚本、{@code --commandmap} 同一条规则）。 */
    private Path resolveLogFile(Path workingDirectory) {
        return resolve(workingDirectory, logFile);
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
     * <p>为什么要用"守护线程 + 超时"来探测，而不是直接读或查 {@code available()}：</p>
     * <ul>
     *   <li>直接读会在交互终端上**挂住**，而"无参数时打印用法帮助"是既有行为（{@code CliSmokeTest} 锁着）；</li>
     *   <li>{@code available()} 在 Windows 的控制台/某些管道句柄上实测要**数秒**才返回
     *       （本机 surefire 下 8.7 秒），会让"跑个帮助"变成等好几秒；</li>
     *   <li>因此在守护线程上读**第一个字节**：立刻拿到数据 → 继续读完（管道形态）；
     *       读到 EOF（如 {@code < NUL}）→ 视为没有脚本；超时 → 也视为没有脚本。
     *       探测线程是守护线程，真挂住了也不会拖住进程退出。</li>
     * </ul>
     *
     * @return 脚本文本；"没有脚本"返回 null（并保持 {@link #stdinError} 为 null）
     */
    private String readStdinIfAvailable() {
        if (System.console() != null) {
            // 交互式终端：不把键盘输入当脚本（无参数时应该打印帮助）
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
     * （{@code FileInputStream} 的 native 读不响应 interrupt）。之前用"守护线程读首字节"的写法会让该线程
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

    /** 严格 UTF-8 解码（决策 19）；失败时报可读错误并返回 null。 */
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
