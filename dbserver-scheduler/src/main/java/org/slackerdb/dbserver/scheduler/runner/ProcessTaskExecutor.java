package org.slackerdb.dbserver.scheduler.runner;

import org.slackerdb.dbserver.scheduler.meta.TaskTemplateLoader;
import org.slf4j.Logger;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 外部进程执行器：SHELL / COMMAND 直接跑命令行；HOP 跑 {@code hop-run} 命令行。
 *
 * <p>行为对齐历史实现（老 scheduler 的 {@code SingleProcessRunner}），并修正其缺陷：</p>
 * <ul>
 *   <li>stdout+stderr 合并后由泵线程读取，解码后以 UTF-8 <b>追加</b>写入本次执行专属日志文件
 *       （HOP 子进程被要求输出 UTF-8；SHELL/COMMAND 按平台本地编码解码）；</li>
 *   <li>超时到点先 {@code destroy()} 再 {@code destroyForcibly()}，最后按平台兜底
 *       （Windows {@code taskkill /F /T}，Unix {@code kill -9}），<b>连同子孙进程一起清理</b>；</li>
 *   <li>{@link #cancel()} 支持用户主动中止（老实现的 {@code terminate()}）；</li>
 *   <li>退出码归一化，超时与中止可区分（见 {@link TaskResult}）。</li>
 * </ul>
 *
 * <p>命令既支持参数数组（HOP，避免手工拼串再切词），也支持整条命令行字符串（SHELL/COMMAND，
 * 复用带引号感知的切词）。</p>
 */
public final class ProcessTaskExecutor {

    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase().contains("win");

    private final Logger logger;

    /** 当前子进程；{@code cancel()} 可能来自其它线程。 */
    private volatile Process process;
    private final AtomicBoolean canceled = new AtomicBoolean(false);

    public ProcessTaskExecutor(Logger logger) {
        this.logger = logger;
    }

    /**
     * 执行一次任务。
     *
     * @return 归一化结果；不会抛出业务异常（启动失败以 {@link TaskResult#EXIT_START_FAILED} 返回）
     */
    public TaskResult execute(TaskRequest request) {
        long start = System.currentTimeMillis();
        Path logFile = request.logFile;
        String logPath = logFile == null ? null : logFile.toAbsolutePath().toString();

        List<String> command;
        Path workDir;
        PrintWriter logWriter = null;
        Thread pump = null;
        try {
            workDir = resolveWorkDir(request);
            command = buildCommand(request);
            prepareLogFile(logFile);
            if (logFile != null) {
                logWriter = new PrintWriter(Files.newBufferedWriter(logFile, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND), true);
            }
        } catch (Exception e) {
            if (logWriter != null) {
                logWriter.close();
            }
            logger.error("[RUNNER] 任务[{}/{}]准备执行环境失败: {}", request.runId, request.taskName, e.getMessage(), e);
            return TaskResult.failed(e.getMessage(), System.currentTimeMillis() - start, logPath);
        }

        if (command.isEmpty()) {
            if (logWriter != null) {
                logWriter.close();
            }
            return TaskResult.failed("empty command", System.currentTimeMillis() - start, logPath);
        }

        logger.info("[RUNNER] 任务[{}/{}] 启动: type={}, timeout={}s, workDir={}, log={}",
                request.runId, request.taskName, request.scriptType,
                request.timeoutSeconds > 0 ? request.timeoutSeconds : "无限制", workDir, logPath);
        logger.info("[RUNNER] 命令行: {}", String.join(" ", command));

        ProcessBuilder builder = new ProcessBuilder(command);
        Map<String, String> env = builder.environment();
        env.putAll(request.processEnv());
        if (!WINDOWS) {
            // Linux 下中文/编码问题：与历史实现保持一致
            env.putIfAbsent("LANG", "en_US.utf8");
        }
        if (workDir != null) {
            builder.directory(workDir.toFile());
        }
        builder.redirectErrorStream(true);
        // 不能把子进程字节流直接 append 到日志：子进程可能输出本地代码页（GBK），
        // 而调度器自己的日志是 UTF-8；混写后按 UTF-8 读取会抛 MalformedInputException。
        // 这里改为管道 + 泵线程，解码后统一以 UTF-8 落盘。
        //
        // HOP：HopCommandBuilder 通过 HOP_WINDOWS_SHELL_ENCODING 与 HOP_OPTIONS 强制子进程
        // 以 UTF-8 输出（见 environment()），因此这里必须按 UTF-8 解码。
        // SHELL/COMMAND：没有编码约定，沿用 native.encoding（Windows 中文为 GBK）。
        Charset outputCharset = isHop(request) ? StandardCharsets.UTF_8 : nativeCharset();
        // 逐行解码时的兜底编码：HOP 正常是 UTF-8，万一脚本没按约定输出则回退本地编码；
        // SHELL/COMMAND 相反（本地编码优先，UTF-8 兜底）。
        Charset fallbackCharset = isHop(request) ? nativeCharset() : StandardCharsets.UTF_8;
        try {
            process = builder.start();
        } catch (IOException e) {
            if (logWriter != null) {
                logWriter.close();
            }
            logger.error("[RUNNER] 任务[{}/{}] 进程启动失败: {}", request.runId, request.taskName, e.getMessage(), e);
            return TaskResult.failed("进程启动失败: " + e.getMessage(),
                    System.currentTimeMillis() - start, logPath);
        }

        long pid = process.pid();
        logger.info("[RUNNER] 任务[{}/{}] 进程已启动, PID={}", request.runId, request.taskName, pid);

        final Process started = process;
        final PrintWriter writer = logWriter;
        pump = new Thread(() -> pumpOutput(started, writer, outputCharset, fallbackCharset),
                "scheduler-task-log-" + pid);
        pump.setDaemon(true);
        pump.start();

        Integer exitCode = null;
        boolean timedOut = false;
        try {
            if (request.timeoutSeconds > 0) {
                boolean finished = process.waitFor(request.timeoutSeconds, TimeUnit.SECONDS);
                if (!finished) {
                    timedOut = true;
                    appendLog(logWriter, String.format(
                            "[%s] 任务[%s/%s] 进程 PID[%d] 执行超时：已运行 %d 秒，上限 %d 秒，将清理该进程及其子进程。",
                            LocalDateTime.now().format(TIME_FORMAT), request.runId, request.taskName,
                            pid, (System.currentTimeMillis() - start) / 1000, request.timeoutSeconds));
                    logger.warn("[RUNNER] 任务[{}/{}] 执行超时({}s)，强制终止 PID={}",
                            request.runId, request.taskName, request.timeoutSeconds, pid);
                    killTree(pid, request);
                } else {
                    exitCode = process.exitValue();
                }
            } else {
                exitCode = process.waitFor();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.warn("[RUNNER] 任务[{}/{}] 等待被中断，终止进程 PID={}", request.runId, request.taskName, pid);
            killTree(pid, request);
        }

        long duration = System.currentTimeMillis() - start;
        TaskResult result = new TaskResult();
        result.durationMs = duration;
        result.logFile = logPath;
        result.timedOut = timedOut;

        if (timedOut) {
            result.exitCode = TaskResult.EXIT_TIMEOUT;
            result.errorMessage = "执行超时(" + request.timeoutSeconds + "s)";
        } else if (canceled.get()) {
            result.exitCode = TaskResult.EXIT_CANCELED;
            result.canceled = true;
            result.errorMessage = "任务被中止";
        } else {
            result.exitCode = exitCode == null ? TaskResult.EXIT_START_FAILED : exitCode;
        }

        if (pump != null) {
            try {
                pump.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (logWriter != null) {
            synchronized (logWriter) {
                logWriter.close();
            }
        }

        logger.info("[RUNNER] 任务[{}/{}] 结束: {}", request.runId, request.taskName, result.describe());
        return result;
    }

    /** 主动中止：清理进程树，并让 {@link #execute} 返回"已中止"。 */
    public void cancel() {
        canceled.set(true);
        Process current = process;
        if (current != null && current.isAlive()) {
            logger.info("[RUNNER] 收到中止请求，清理进程树 PID={}", current.pid());
            killTree(current.pid(), null);
        }
    }

    public boolean isCanceled() {
        return canceled.get();
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private static boolean isHop(TaskRequest request) {
        return request.scriptType != null && "HOP".equalsIgnoreCase(request.scriptType.trim());
    }

    private static Path resolveWorkDir(TaskRequest request) {
        if (request.workDir != null) {
            return request.workDir;
        }
        return request.runHome;
    }

    /**
     * 构造命令行：HOP 交给 {@link HopCommandBuilder}，SHELL/COMMAND 按平台包装成"经 shell 执行一条命令行"。
     *
     * <p>类型白名单只有一处（{@link TaskTemplateLoader#SCRIPT_TYPES}）：不在名单里的一律**明确失败**，
     * 绝不当成命令行去执行。{@code SQL} 曾经是一条独立分支（只会抛错），现已并入这条通用判定——
     * SQL 不再是一个"可选类型"，而是"未支持类型"，错误信息里仍给出正确的出路（写进 HOP 工作流）。</p>
     */
    private List<String> buildCommand(TaskRequest request) {
        String scriptType = request.scriptType == null ? ""
                : request.scriptType.trim().toUpperCase(java.util.Locale.ROOT);
        if ("HOP".equals(scriptType)) {
            return HopCommandBuilder.buildCommand(request);
        }
        if (!TaskTemplateLoader.SCRIPT_TYPES.contains(scriptType)) {
            throw new IllegalStateException("不支持的任务类型: [" + scriptType + "]（可用: "
                    + TaskTemplateLoader.SCRIPT_TYPES + "；SQL 请写进 HOP 工作流的 SQL action）");
        }
        String script = request.script == null ? "" : request.script.trim();
        if (script.isEmpty()) {
            return List.of();
        }
        if (!WINDOWS) {
            // POSIX：{@code sh -c} 只把**紧跟 -c 的第一个参数**当作命令串，其余参数会变成 $0/$1…。
            // 所以整条命令串必须原样作为唯一的 -c 操作数：
            //   ["sh","-c","echo HELLO"]     -> 打印 HELLO
            //   ["sh","-c","echo","HELLO"]   -> 只执行 echo，$0=HELLO，打印**空行**
            // 后者会让 "my-job.sh --fast" 这类带参数的命令静默丢掉参数（只剩脚本名被当命令执行）。
            return List.of("sh", "-c", script);
        }
        // Windows：.bat/.cmd 无法被 CreateProcess 直接执行，必须显式经 cmd /c 包装；
        // 而 cmd 会把 argv 重新拼成一条命令行，所以这里切词后再逐个传是安全的。
        List<String> args = splitCommandLine(script);
        if (args.isEmpty()) {
            return List.of();
        }
        List<String> command = new ArrayList<>();
        command.add("cmd");
        command.add("/c");
        command.addAll(args);
        return command;
    }

    private static void prepareLogFile(Path logFile) throws IOException {
        if (logFile == null) {
            return;
        }
        Path parent = logFile.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        if (!Files.exists(logFile)) {
            Files.createFile(logFile);
        }
    }

    /** 向日志追加一行（用于超时/中止说明）；与泵线程共用同一个 writer，避免字节交错。 */
    private static void appendLog(PrintWriter logWriter, String message) {
        if (logWriter == null) {
            return;
        }
        synchronized (logWriter) {
            logWriter.println(message);
        }
    }

    /**
     * 把子进程输出逐行解码后，统一以 UTF-8 写入任务日志。
     *
     * <p>优先用 {@code primary} 严格解码；某行不是合法 {@code primary} 编码时回退到
     * {@code fallback}。这样既能正确处理我们强制 UTF-8 的 HOP 输出，也能兼容
     * 自定义包装脚本/子工具仍按本地代码页输出的情况，不会把整份日志变成乱码。</p>
     */
    private void pumpOutput(Process process, PrintWriter logWriter, Charset primary, Charset fallback) {
        try (BufferedInputStream in = new BufferedInputStream(process.getInputStream());
             ByteArrayOutputStream line = new ByteArrayOutputStream()) {
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') {
                    writeLogLine(logWriter, line.toByteArray(), primary, fallback);
                    line.reset();
                } else {
                    line.write(b);
                }
            }
            if (line.size() > 0) {
                writeLogLine(logWriter, line.toByteArray(), primary, fallback);
            }
        } catch (IOException e) {
            logger.debug("[RUNNER] 读取进程输出结束: {}", e.getMessage());
        }
    }

    private static void writeLogLine(PrintWriter logWriter, byte[] bytes, Charset primary, Charset fallback) {
        if (logWriter == null) {
            return;
        }
        int length = bytes.length;
        if (length > 0 && bytes[length - 1] == '\r') {
            length--;
        }
        String text;
        try {
            text = primary.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, 0, length))
                    .toString();
        } catch (CharacterCodingException e) {
            text = new String(bytes, 0, length, fallback);
        }
        synchronized (logWriter) {
            logWriter.println(text);
        }
    }

    /**
     * SHELL/COMMAND 子进程实际使用的本地编码。JDK18+ 的 defaultCharset 默认是 UTF-8（JEP 400），
     * 但 Windows 的 cmd 仍按控制台代码页输出，因此优先用 native.encoding。
     * （HOP 子进程由 {@link HopCommandBuilder} 强制 UTF-8，不依赖这里。）
     */
    private static Charset nativeCharset() {
        String name = System.getProperty("native.encoding");
        if (name != null && !name.isBlank()) {
            try {
                return Charset.forName(name);
            } catch (RuntimeException ignored) {
                // fall through to defaultCharset
            }
        }
        return Charset.defaultCharset();
    }

    /**
     * 清理进程及其全部子孙进程：先优雅终止，再强制终止，最后按平台兜底。
     *
     * <p>仅在清理彻底失败时抛异常（与历史实现一致：宁可报错也不留下孤儿进程）。</p>
     */
    private void killTree(long pid, TaskRequest request) {
        Process current = process;
        ProcessHandle handle = current != null && current.pid() == pid
                ? current.toHandle()
                : ProcessHandle.of(pid).orElse(null);
        if (handle == null) {
            return;
        }

        List<ProcessHandle> descendants = handle.descendants().filter(ProcessHandle::isAlive).toList();
        for (ProcessHandle child : descendants) {
            terminate(child, "子进程");
        }

        if (handle.isAlive()) {
            terminate(handle, "主进程");
        }

        List<ProcessHandle> remaining = handle.descendants().filter(ProcessHandle::isAlive).toList();
        if (handle.isAlive() || !remaining.isEmpty()) {
            logger.error("[RUNNER] 进程清理失败: 主进程alive={}, 残留子孙={}", handle.isAlive(), remaining.size());
            throw new IllegalStateException("Process stop failed. it is still running: pid=" + pid);
        }
        logger.info("[RUNNER] 进程 PID={} 及其子进程已清理完毕", pid);
    }

    private void terminate(ProcessHandle handle, String what) {
        if (!handle.isAlive()) {
            return;
        }
        handle.destroy();
        if (waitForExit(handle, 5)) {
            return;
        }
        handle.destroyForcibly();
        if (waitForExit(handle, 2)) {
            return;
        }
        logger.warn("[RUNNER] {}优雅/强制终止均失败, PID={}, 走后端兜底清理", what, handle.pid());
        forceKillByPid(handle.pid());
    }

    private static boolean waitForExit(ProcessHandle handle, long seconds) {
        try {
            return handle.onExit().orTimeout(seconds, TimeUnit.SECONDS)
                    .thenApply(h -> true).exceptionally(e -> false).get();
        } catch (Exception e) {
            return false;
        }
    }

    private static void forceKillByPid(long pid) {
        try {
            List<String> command;
            if (WINDOWS) {
                command = List.of("taskkill", "/F", "/T", "/PID", String.valueOf(pid));
            } else {
                command = List.of("kill", "-9", String.valueOf(pid));
            }
            Process killer = new ProcessBuilder(command).start();
            killer.waitFor(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("Process stop failed. it is still running: pid=" + pid, e);
        }
    }

    /**
     * 命令行切词：按空白切分，引号内保留（引号本身去掉）。
     *
     * <p>仅用于 SHELL/COMMAND 类型的整条命令行。HOP 类型走参数数组，不经过这里，
     * 因此路径含空格也不会被切错。</p>
     */
    static List<String> splitCommandLine(String commandLine) {
        List<String> result = new ArrayList<>();
        if (commandLine == null || commandLine.isBlank()) {
            return result;
        }
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        char quoteChar = '"';
        for (int i = 0; i < commandLine.length(); i++) {
            char c = commandLine.charAt(i);
            if (c == '"' || c == '\'') {
                if (!inQuotes) {
                    inQuotes = true;
                    quoteChar = c;
                } else if (c == quoteChar) {
                    inQuotes = false;
                } else {
                    current.append(c);
                }
            } else if (Character.isWhitespace(c) && !inQuotes) {
                if (!current.isEmpty()) {
                    result.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(c);
            }
        }
        if (!current.isEmpty()) {
            result.add(current.toString());
        }
        return result;
    }

    /** 供测试：把命令数组渲染成可读字符串。 */
    static String describe(List<String> command) {
        return String.join(" ", command);
    }

    /** 供调用方判断日志文件是否可写（避免任务跑完才发现日志目录没权限）。 */
    static boolean isWritable(File dir) {
        return dir != null && dir.isDirectory() && dir.canWrite();
    }
}
