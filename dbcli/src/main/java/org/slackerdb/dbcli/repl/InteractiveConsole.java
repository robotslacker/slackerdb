package org.slackerdb.dbcli.repl;

import org.slackerdb.dbcli.CliVersionProvider;
import org.slackerdb.dbcli.engine.ScriptContext;
import org.slackerdb.dbcli.engine.ScriptRunner;
import org.slackerdb.dbcli.engine.ScriptSession;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.List;

/**
 * 交互式控制台（M1 验收第 4 条）：**取行 → 交给引擎 → 打印引擎产出**，仅此而已。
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
 *       {@code --nologo} 时不打印；</li>
 *   <li><b>提示符形状</b>：主提示符 {@code "dbcli> "}；缓冲里还有没写完的语句时用
 *       {@code "   > "}，与批处理里"语句跨行"是同一件事的两种表现。</li>
 * </ul>
 *
 * <h2>退出</h2>
 * <p>{@code _EXIT n}/{@code _QUIT n}、Ctrl-D（EOF）都会结束控制台；
 * 退出码与批处理同一口径（{@link ScriptContext#finalExitCode()}：显式非 0 码优先，
 * 否则有错误为 1）。Ctrl-C 只取消当前这条输入（丢掉没写完的缓冲），不退出。</p>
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
        try (ScriptSession session = runner.openSession("<console>", null, List.of())) {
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
                session.feedLine(line);
            }
            session.finish();
        }
        return context.finalExitCode();
    }

    /** 横幅（两行：版本 + 用法提示与连接状态），只写 {@code banner}。 */
    private void printBanner() {
        banner.println(versionLine());
        banner.println("Interactive console. Type _HELP for the command list, _EXIT or Ctrl-D to quit. "
                + (context.sqlExecutor().isConnected() ? "Connected." : "Not connected."));
        banner.flush();
    }

    private static String versionLine() {
        try {
            String[] version = new CliVersionProvider().getVersion();
            if (version.length > 0 && version[0] != null && !version[0].isBlank()) {
                return version[0];
            }
        } catch (Exception ignored) {
            // 版本信息缺失不该让控制台起不来（与 CliVersionProvider 的取舍一致）
        }
        return "dbcli (SlackerDB command line client)";
    }

    private static String messageOf(IOException failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }
}
