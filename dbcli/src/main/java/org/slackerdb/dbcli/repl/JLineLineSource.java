package org.slackerdb.dbcli.repl;

import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.jline.terminal.impl.DumbTerminal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * {@link LineSource} 的生产实现：JLine 终端上的行编辑 + 历史。
 *
 * <p>够用即可：上下键翻历史（{@code LineReaderBuilder} 默认挂一个内存
 * {@code DefaultHistory}）、行编辑与 Ctrl-C 中断；不做补全、语法高亮与 bottom toolbar。</p>
 *
 * <p><b>Ctrl-C 与 Ctrl-D</b>：JLine 分别抛 {@link UserInterruptException} 与
 * {@link EndOfFileException}，这里映射成"中断"与"EOF 返回 null"——这是两种不同的控制流，
 * 控制台必须区别对待（丢缓冲 vs 收尾退出）。</p>
 *
 * <p><b>终端创建</b>：有真控制台时用聚合件 {@code org.jline:jline} 自带的系统终端实现（Windows 走
 * jansi/jna/jni，任一可用即得真终端）；没有控制台时（CI / 管道 / 重定向）由 {@link #system()}
 * 显式建一个 dumb 终端，**输出接 stderr**——见该方法的注释：JLine 自己的 dumb 回退会把提示符写进
 * stdout，那正是 dbcli 的数据通道。</p>
 */
public final class JLineLineSource implements LineSource {

    private final Terminal terminal;
    private final LineReader reader;

    public JLineLineSource(Terminal terminal) {
        this.terminal = terminal;
        // 不显式给 History：LineReaderBuilder.build() 会挂一个内存 DefaultHistory（够用）。
        // BRACKETED_PASTE 显式打开：粘贴多行时 JLine 把整段作为一次输入返回（含换行），
        // 控制台按行喂进会话（语句仍只在 ';' / 顶格 '/' 处收尾），因此整段不会被当成"半行一条语句"。
        this.reader = LineReaderBuilder.builder()
                .terminal(terminal)
                .option(LineReader.Option.BRACKETED_PASTE, true)
                .build();
    }

    /**
     * 建一个系统终端上的取行器。
     *
     * <p><b>有真控制台</b>（{@code System.console() != null}，与 {@code Cli} 进控制台的判据一致）时用
     * JLine 的系统终端：行编辑、历史、原始模式信号都由它提供。输出优先指向 stderr
     * （{@code systemOutput(SysErr)}）：提示符与行回显是"给人看的东西"，而 stdout 在 dbcli 里是
     * <b>数据通道</b>（要被 {@code _COMPARE} 与期望文件逐字节比对，§3.7），
     * {@code dbcli > out.txt} 时提示符绝不能跟着进去。用 {@code SysErr} 而不是 {@code ForcedSysErr}：
     * 终端实现不支持 stderr 时会自己回退，不会因为这一项让控制台起不来。</p>
     *
     * <p><b>没有真控制台</b>时（CI、IDE 控制台、stdin 被重定向的管道形态、
     * stdout/stderr 被重定向）**直接**建一个"输入 = 进程 stdin、输出 = 进程 **stderr**"的
     * {@link DumbTerminal}，不交给 JLine 自己退化。原因是 JLine 的 dumb 回退会：</p>
     * <ol>
     *   <li>把终端输出接在 <b>stdout</b> 上（它在 {@code computeSystemOutput()/select()} 里挑一个
     *       "可用的系统流"，stderr 是文件时它挑 stdout）——提示符与行回显就会污染数据通道；</li>
     *   <li>也可能挑中真正的控制台（{@code CONIN$}/{@code /dev/tty}）——那时管道里的输入会被无视，
     *       控制台卡在键盘上。</li>
     * </ol>
     * <p>自己建 {@code DumbTerminal}（类型 {@code dumb}）两件事都不会发生，
     * 且 {@code LineReaderImpl} 正是按 {@code getType()} 以 {@code dumb} 开头来选"逐行读取"那条路，
     * 所以这仍是**真的 JLine 取行链路**，只是显示面在 stderr、没有行编辑能力。
     * 字符集显式给 UTF-8（dbcli 只支持 UTF-8），不跟平台默认字符集走。</p>
     */
    public static JLineLineSource system() throws IOException {
        if (System.console() != null) {
            return new JLineLineSource(TerminalBuilder.builder()
                    .system(true)
                    .systemOutput(TerminalBuilder.SystemOutput.SysErr)
                    .build());
        }
        return new JLineLineSource(new DumbTerminal("dbcli", "dumb", System.in, System.err,
                StandardCharsets.UTF_8));
    }

    @Override
    public String readLine(String prompt) throws IOException, InputInterruptedException {
        try {
            return reader.readLine(prompt);
        } catch (UserInterruptException interrupted) {
            throw new InputInterruptedException("Input interrupted by the user (Ctrl-C).", interrupted);
        } catch (EndOfFileException endOfInput) {
            return null;
        }
    }

    @Override
    public Runnable captureInterrupt(Runnable action) {
        Terminal.SignalHandler previous;
        try {
            previous = terminal.handle(Terminal.Signal.INT, signal -> action.run());
        } catch (RuntimeException | Error unsupported) {
            // 没有信号能力（Dumb 终端、安全策略）：执行期取消不可用，其它功能不受影响
            return () -> {
            };
        }
        return () -> {
            try {
                terminal.handle(Terminal.Signal.INT, previous);
            } catch (RuntimeException | Error ignored) {
                // 恢复失败没有补救手段：进程随后退出，已执行的语句不受影响
            }
        };
    }

    @Override
    public void close() throws IOException {
        // LineReader 接口本身不带 close()（实现类才有），因此按能力关闭；
        // 终端关掉之后 JLine 自己也收尾了，这里不必再判断状态
        if (reader instanceof java.io.Closeable closeable) {
            closeable.close();
        }
        terminal.close();
    }
}
