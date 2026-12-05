package org.slackerdb.dbcli.engine.command;

import org.slackerdb.common.utils.OSUtil;
import org.slackerdb.dbcli.common.DbcliPaths;
import org.slackerdb.dbcli.job.ProcessTree;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * {@code _HOST <命令>}：在脚本的工作目录里跑一条本地命令。
 *
 * <p>stdout 逐行当**数据**、stderr 逐行当**错误**输出（两路不交织）；退出码非 0 计一次错误。
 * 多行块（{@code _HOST """…"""}）在 IR 里是 {@code " & "} 连接的多条命令，拆分必须
 * **按引号感知**：直接 split 会把 {@code echo "a & b"} 切成两条，等于替 shell 解析命令行。</p>
 *
 * <p><b>可中断</b>：两侧输出都由 daemon 抽水线程读走（管道写满会把子进程和我们一起卡死），
 * 主流程只阻塞在可中断的 {@code waitFor}/{@code get} 上；停止请求一到（或线程被 interrupt）就销毁
 * 本地子进程并如实报告，绝不留孤儿进程。</p>
 */
public final class HostCommand implements ScriptCommand {

    @Override
    public Set<String> names() {
        return Set.of("HOST");
    }

    @Override
    public void execute(CommandCall call, Map<String, Object> ir) {
        String script = ir.get("script") == null ? "" : String.valueOf(ir.get("script"));
        if (script.isBlank()) {
            call.reportError("Missing command for _HOST.");
            return;
        }
        for (String command : splitHostCommands(script)) {
            String single = command.strip();
            if (single.isEmpty()) {
                continue;
            }
            Integer exitCode = runHostCommand(call, single);
            if (exitCode == null) {
                return;
            }
            if (exitCode != 0) {
                call.reportError("Command [" + single + "] finished with exit code [" + exitCode + "].");
            }
            if (call.context().exitRequested()) {
                return;
            }
        }
    }

    /**
     * 按 {@code " & "} 拆分多条命令，**跳过引号里的内容**（引号里的 {@code &} 是数据）。
     *
     * <p>反斜杠转义按"吞掉下一个字符"处理，与脚本其它地方（行切分、语句边界）的引号规则一致。</p>
     */
    static List<String> splitHostCommands(String script) {
        List<String> commands = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inSingleQuote = false;
        boolean inDoubleQuote = false;
        for (int index = 0; index < script.length(); index++) {
            char character = script.charAt(index);
            if (inSingleQuote || inDoubleQuote) {
                char quote = inSingleQuote ? '\'' : '"';
                if (character == '\\' && index + 1 < script.length()) {
                    current.append(character).append(script.charAt(index + 1));
                    index++;
                    continue;
                }
                if (character == quote) {
                    inSingleQuote = false;
                    inDoubleQuote = false;
                }
                current.append(character);
                continue;
            }
            if (character == '\'') {
                inSingleQuote = true;
            } else if (character == '"') {
                inDoubleQuote = true;
            } else if (character == ' ' && index + 2 < script.length()
                    && script.charAt(index + 1) == '&' && script.charAt(index + 2) == ' ') {
                commands.add(current.toString());
                current.setLength(0);
                index += 2;
                continue;
            }
            current.append(character);
        }
        commands.add(current.toString());
        return commands;
    }

    /**
     * 跑一条本地命令。
     *
     * @return 退出码；启动/等待失败或中途被停掉返回 null（错误已报）
     */
    private Integer runHostCommand(CommandCall call, String command) {
        List<String> argv = OSUtil.isWindows()
                ? List.of("cmd.exe", "/c", command)
                : List.of("/bin/sh", "-c", command);
        ProcessBuilder builder = new ProcessBuilder(argv);
        builder.directory(call.context().workingDirectory().toFile());
        builder.environment().put(DbcliPaths.ENV_HOME,
                call.context().paths().home().toString());
        builder.environment().put(DbcliPaths.ENV_WORK,
                call.context().paths().work().toString());
        builder.environment().put(DbcliPaths.ENV_OUTPUT,
                call.context().paths().output().toString());
        builder.redirectErrorStream(false);
        // 子进程不从 dbcli 读输入：否则一条会读标准输入的命令会一直挂到被 _JOB/Ctrl-C 停掉
        builder.redirectInput(ProcessBuilder.Redirect.from(new java.io.File(OSUtil.isWindows() ? "NUL" : "/dev/null")));
        Process process = null;
        try {
            process = builder.start();
            List<String> stdoutLines = java.util.Collections.synchronizedList(new ArrayList<>());
            List<String> stderrLines = java.util.Collections.synchronizedList(new ArrayList<>());
            CompletableFuture<Void> stdoutDone = pump(process.getInputStream(), stdoutLines, "dbcli-host-stdout");
            CompletableFuture<Void> stderrDone = pump(process.getErrorStream(), stderrLines, "dbcli-host-stderr");
            while (!process.waitFor(CommandHost.STOP_POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                if (call.host().stopRequested()) {
                    destroyProcess(process);
                    call.reportError("Host command stopped [" + command + "].");
                    return null;
                }
            }
            int exitCode = process.exitValue();
            // 命令本身已经结束。输出管道正常会立刻读到 EOF；但命令若拉起了后台进程（"server.sh start &"），
            // 后台进程继承了管道写端，EOF 要等它退出才来。改造前这里每路等 30 秒后整条命令判失败、输出全丢。
            // 现在只给一个短暂的收尾时间，之后用已读到的内容，并关掉管道让抽水线程退出。
            awaitOutput(stdoutDone, stderrDone);
            closeQuietly(process.getInputStream());
            closeQuietly(process.getErrorStream());
            for (String line : snapshot(stdoutLines)) {
                call.context().output().printData(line);
            }
            for (String line : snapshot(stderrLines)) {
                call.context().output().printError(line);
            }
            return exitCode;
        } catch (IOException startFailed) {
            call.reportError("Cannot run host command [" + command + "]: " + startFailed.getMessage());
            return null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            destroyProcess(process);
            call.reportError("Host command interrupted [" + command + "].");
            return null;
        } catch (Exception pumpFailed) {
            destroyProcess(process);
            call.reportError("Host command failed [" + command + "]: " + messageOf(pumpFailed));
            return null;
        }
    }

    /**
     * 本地命令输出的解码字符集：平台原生编码（{@code native.encoding}）。
     *
     * <p>不能用 {@link Charset#defaultCharset()}：JDK 18 起（JEP 400）它恒为 UTF-8，
     * 中文 Windows 上 {@code cmd.exe} 的 GBK 输出会被解成乱码。macOS/Linux 上两者都是 UTF-8。</p>
     */
    private static final Charset NATIVE_CHARSET = nativeCharset();

    private static Charset nativeCharset() {
        String name = System.getProperty("native.encoding");
        try {
            return name == null ? Charset.defaultCharset() : Charset.forName(name);
        } catch (RuntimeException unsupported) {
            return Charset.defaultCharset();
        }
    }

    /** 命令结束后等输出管道收尾的最长时间（两路合计）。 */
    private static final long OUTPUT_DRAIN_MILLIS = 2_000L;

    /** 起一条 daemon 抽水线程把一路输出逐行读进 {@code sink}（线程名固定，便于线程卫生排查）。 */
    private static CompletableFuture<Void> pump(InputStream stream, List<String> sink, String threadName) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        Thread pump = new Thread(() -> {
            readLines(stream, sink);
            done.complete(null);
        }, threadName);
        pump.setDaemon(true);
        pump.start();
        return done;
    }

    private static void awaitOutput(CompletableFuture<Void> stdoutDone, CompletableFuture<Void> stderrDone)
            throws InterruptedException {
        try {
            CompletableFuture.allOf(stdoutDone, stderrDone).get(OUTPUT_DRAIN_MILLIS, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException stillHeldByBackgroundProcess) {
            // 管道被后台进程占着：不是错误，用已读到的内容
        } catch (java.util.concurrent.ExecutionException impossible) {
            // 抽水线程不会异常完成
        }
    }

    private static List<String> snapshot(List<String> lines) {
        synchronized (lines) {
            return new ArrayList<>(lines);
        }
    }

    private static void closeQuietly(InputStream stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
            // 收尾动作，失败无所谓
        }
    }

    /**
     * 销毁本地子进程**及其整棵进程树**（先优雅，再强杀），失败不报错：调用方已经在收尾，
     * 报错只会盖住真正的原因（实现在 {@link ProcessTree}，与 {@code mode=process} 的作业共用）。
     */
    private static void destroyProcess(Process process) {
        ProcessTree.destroy(process, CommandHost.STOP_POLL_MILLIS);
    }

    /**
     * 读子进程的一路输出。
     *
     * <p>解码用**平台原生编码**（见 {@link #NATIVE_CHARSET}）：本地命令按平台编码输出（中文 Windows 的 {@code cmd.exe} 是 GBK），
     * 硬按 UTF-8 解会把中文命令输出变成乱码；这与"脚本/期望文件只支持 UTF-8"不冲突。</p>
     */
    private static void readLines(InputStream stream, List<String> lines) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(stream, NATIVE_CHARSET))) {
            String line;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
            }
        } catch (IOException readFailed) {
            // 进程输出读不完（含收尾时被主动关闭）时保留已读到的行（异常不冒出去）
        }
    }

    private static String messageOf(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }
}
