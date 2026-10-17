package org.slackerdb.dbcli.repl;

import org.slackerdb.dbcli.BuildInfo;
import org.slackerdb.dbcli.engine.ScriptContext;
import org.slackerdb.dbcli.engine.ScriptRunner;
import org.slackerdb.dbcli.engine.ScriptSession;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.List;

/**
 * 交互式控制台：**取行 → 交给引擎 → 打印引擎产出**，仅此而已。
 *
 * <h2>为什么它这么薄</h2>
 * <p>控制台自己不做语句切分、不做变量替换、不打印结果：那些都在
 * {@link ScriptSession}（累积与切分）与 {@link ScriptRunner}（执行与输出）里，
 * 与 {@code --execute} 批处理**完全同一段代码**。于是"同一脚本用 {@code --execute} 跑"与
 * "逐行粘进控制台跑"的 stdout、{@code --logfile} 内容天然一致；控制台只多出两样东西：
 * 提示符与"语句没写完时的续行提示"。</p>
 *
 * <h2>提示符与横幅去哪了（§3.7）</h2>
 * <ul>
 *   <li><b>提示符</b>：写给 {@link LineSource}（生产实现是 JLine 终端），不经过 stdout 数据通道；</li>
 *   <li><b>横幅</b>：走 <b>stderr</b>（它既不是数据也不是错误，但绝不能污染 stdout），
 *       {@code --nologo} 时不打印；内容只有**客户端名字**加一行用法/连接状态提示
 *       —— 版本与构建时间只在 {@code --version} 里出现（避免横幅每次构建都变）；</li>
 *   <li><b>提示符形状</b>：主提示符 {@code "dbcli> "}；缓冲里还有没写完的语句时用
 *       {@code "   > "}，与批处理里"语句跨行"是同一件事的两种表现。</li>
 * </ul>
 *
 * <h2>退出</h2>
 * <p>{@code _EXIT n}/{@code _QUIT n}、Ctrl-D（EOF）都会结束控制台；
 * 退出码与批处理同一口径（{@link ScriptContext#finalExitCode()}：显式非 0 码优先，
 * 否则有错误为 1）。Ctrl-C 分两种情况：提示符处取消当前输入（丢掉没写完的缓冲），
 * **执行期**取消正在跑的语句（{@code Statement.cancel()}），都不退出。</p>
 *
 * <h2>回车即执行</h2>
 * <p>控制台里一条输入敲完回车就执行（不必写 {@code ;}）；要手写多行语句时行尾写 {@code \} 续行，
 * 或者继续用 {@code ;} 收尾（粘贴带 {@code ;} 的脚本仍然照旧）。批处理/管道形态**不受影响**，
 * 仍以 {@code ;} / 行首 {@code /} 收尾。</p>
 *
 * <p><b>粘贴是一个输入单元</b>：取行实现一次返回多行（JLine 的 bracketed paste）时，整段交给
 * {@link org.slackerdb.dbcli.engine.ScriptSession#feedPaste(String)}——段内按 {@code ;} 切分，
 * 尾部没有 {@code ;} 的部分整体执行一条，所以"粘贴一段多行查询"不会被逐行执行。</p>
 */
public final class InteractiveConsole {

    /** 主提示符。 */
    public static final String PROMPT = "dbcli> ";

    /** 续行提示符（语句还没写完时）。 */
    public static final String CONTINUATION_PROMPT = "   > ";

    private final ScriptRunner runner;
    private final ScriptContext context;
    private final LineSource lines;
    private final PrintWriter banner;
    private final boolean noLogo;

    /**
     * @param banner 横幅/控制台级提示的去处（生产是 stderr；绝不是 stdout）
     */
    public InteractiveConsole(ScriptRunner runner, ScriptContext context, LineSource lines,
                              PrintWriter banner, boolean noLogo) {
        this.runner = runner;
        this.context = context;
        this.lines = lines;
        this.banner = banner;
        this.noLogo = noLogo;
    }

    /** 跑控制台直到 EOF / {@code _EXIT}，返回进程退出码。 */
    public int run() {
        if (!noLogo) {
            printBanner();
        }
        try (ScriptSession session = runner.openSession("<console>", null, List.of(), false)) {
            while (!context.exitRequested()) {
                String prompt = session.isIncomplete() ? CONTINUATION_PROMPT : PROMPT;
                String line;
                try {
                    line = lines.readLine(prompt);
                } catch (InputInterruptedException interrupted) {
                    // Ctrl-C：取消当前这条输入（丢掉没写完的缓冲），回到主提示符
                    session.reset();
                    continue;
                } catch (IOException readFailed) {
                    banner.println("Cannot read from the console: " + messageOf(readFailed));
                    banner.flush();
                    return 1;
                }
                if (line == null) {
                    break;
                }
                // 执行期 Ctrl-C：只在这一行（可能包含一条长语句）执行期间接管 SIGINT；
                // 提示符处不碰它，仍然是 JLine 自己的"取消当前输入"。
                // 执行期 Ctrl-C：只在这一行（可能包含一条长语句）执行期间接管 SIGINT；
                // 提示符处不碰它，仍然是取行实现自己的"取消当前输入"。
                Runnable restore = lines.captureInterrupt(this::cancelRunningStatement);
                try {
                    if (line.indexOf('\n') >= 0) {
                        // 一次粘贴（JLine 的 bracketed paste 会把整段作为一个输入返回）：
                        // 整段当一个输入单元，而不是逐行执行
                        session.feedPaste(line);
                    } else {
                        session.feedConsoleLine(line);
                    }
                } finally {
                    restore.run();
                }
            }
            session.finish();
        }
        return context.finalExitCode();
    }

    /**
     * 执行期 Ctrl-C 的动作：取消当前语句并在 stderr 留一行痕迹。
     *
     * <p>信号本身由取行实现接管（{@link LineSource#captureInterrupt}，生产实现走 JLine 的终端信号），
     * 这里只保留"取消 + 说一句"这个可被单测直接调用的动作。</p>
     */
    void cancelRunningStatement() {
        context.sqlExecutor().cancelCurrentStatement();
        banner.println("^C (cancelling)");
        banner.flush();
    }

    /**
     * 横幅（两行：客户端名字 + 用法提示与连接状态），只写 {@code banner}。
     *
     * <p><b>刻意只打印名字</b>：控制台横幅是每次启动都出现的行，版本串（构建时刻 + git 提交）
     * 不是使用者在这个位置需要的信号，而且它会让横幅每次都不同（对逐字节比对的场景是噪音）。
     * 版本信息只从 {@code --version} 取（见 {@link BuildInfo}）。</p>
     */
    private void printBanner() {
        banner.println(BuildInfo.name());
        banner.println("Interactive console. Type _HELP for the command list, _EXIT or Ctrl-D to quit. "
                + (context.sqlExecutor().isConnected() ? "Connected." : "Not connected."));
        banner.flush();
    }

    private static String messageOf(IOException failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }
}
