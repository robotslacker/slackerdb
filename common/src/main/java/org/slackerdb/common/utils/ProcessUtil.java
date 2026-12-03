package org.slackerdb.common.utils;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 进程管理工具类，支持在 Windows、Linux 和 macOS 上查找和终止进程。
 * 提供了基于进程名、命令行参数等多种查找方式。
 *
 * <p>该类封装了操作系统差异，为上层提供统一的进程管理API：</p>
 * <ul>
 *   <li>Windows: 使用 {@code tasklist}、{@code wmic}、{@code taskkill} 命令</li>
 *   <li>POSIX（Linux / macOS）: 使用 {@code ps}、{@code kill} 命令</li>
 *   <li>同时提供基于 Java 9+ ProcessHandle 的现代实现</li>
 * </ul>
 *
 * <p><b>macOS 与 Linux 的 ps 差异（本类必须处理）：</b></p>
 * <ul>
 *   <li>macOS 的 {@code ps -e} 是“同时显示环境变量”，<b>不是</b>“列出所有进程”；
 *       Linux 的 {@code -e} 才是 all processes。因此统一改用两边都支持的 {@code -A}。</li>
 *   <li>macOS 的 {@code comm} 往往给完整路径（如 {@code /usr/bin/java}），
 *       匹配进程名时要同时比较 basename。</li>
 *   <li>macOS 在非终端输出时会按宽度截断 {@code args}，加 {@code -ww} 取完整命令行。</li>
 *   <li>用 {@code pid=} / {@code args=} 抑制表头，两个平台都不需要再“跳过第一行”。</li>
 * </ul>
 *
 * <p>注意：基于命令的实现可能受限于操作系统权限和环境配置。</p>
 */
public class ProcessUtil {

    /**
     * 根据进程名查找进程 ID（Windows 和 Linux 通用）
     * @param processName 进程名（例如：java.exe, notepad.exe）
     * @return 进程 ID 列表
     */
    public static List<Long> findProcessIdsByName(String processName) throws IOException, InterruptedException {
        if (OSUtil.isWindows()) {
            return findProcessIdsByNameWindows(processName);
        }
        return findProcessIdsByNamePosix(processName);
    }

    /**
     * 根据命令行参数查找进程 ID（Windows 和 Linux 通用）
     * @param commandLineArg 命令行参数（部分匹配）
     * @return 进程 ID 列表
     */
    public static List<Long> findProcessIdsByCommandLine(String commandLineArg) throws IOException, InterruptedException {
        if (OSUtil.isWindows()) {
            return findProcessIdsByCommandLineWindows(commandLineArg);
        }
        return findProcessIdsByCommandLinePosix(commandLineArg);
    }

    /**
     * 终止指定进程 ID 的进程
     * @param pid 进程 ID
     * @return 是否成功终止
     */
    public static boolean killProcess(long pid) throws IOException, InterruptedException {
        if (OSUtil.isWindows()) {
            return killProcessWindows(pid);
        }
        return killProcessPosix(pid);
    }

    /**
     * 终止所有匹配进程名的进程
     * @param processName 进程名
     * @return 成功终止的进程数量
     */
    public static int killProcessesByName(String processName) throws IOException, InterruptedException {
        List<Long> pids = findProcessIdsByName(processName);
        int killed = 0;
        for (Long pid : pids) {
            if (killProcess(pid)) {
                killed++;
            }
        }
        return killed;
    }

    /**
     * 终止所有匹配命令行参数的进程
     * @param commandLineArg 命令行参数
     * @return 成功终止的进程数量
     */
    public static int killProcessesByCommandLine(String commandLineArg) throws IOException, InterruptedException {
        List<Long> pids = findProcessIdsByCommandLine(commandLineArg);
        int killed = 0;
        for (Long pid : pids) {
            if (killProcess(pid)) {
                killed++;
            }
        }
        return killed;
    }

    // Windows 实现
    /**
     * Windows平台：根据进程名查找进程ID。
     * 使用 {@code tasklist /FO CSV /NH} 命令获取进程列表，解析CSV格式输出。
     */
    private static List<Long> findProcessIdsByNameWindows(String processName) throws IOException, InterruptedException {
        List<Long> pids = new ArrayList<>();
        ProcessBuilder pb = new ProcessBuilder("tasklist", "/FO", "CSV", "/NH");
        Process process = pb.start();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                // CSV 格式: "java.exe","1234","Console","1","100,000 K"
                String[] parts = line.split("\",\"");
                if (parts.length >= 2) {
                    String name = parts[0].replace("\"", "");
                    if (name.equalsIgnoreCase(processName)) {
                        String pidStr = parts[1].replace("\"", "");
                        try {
                            pids.add(Long.parseLong(pidStr));
                        } catch (NumberFormatException e) {
                            // 忽略格式错误
                        }
                    }
                }
            }
        }
        process.waitFor();
        return pids;
    }

    /**
     * Windows平台：根据命令行参数查找进程ID。
     * 使用 {@code wmic process get processid,commandline} 命令获取进程命令行信息。
     */
    private static List<Long> findProcessIdsByCommandLineWindows(String commandLineArg) throws IOException, InterruptedException {
        List<Long> pids = new ArrayList<>();
        // 使用 wmic 获取进程命令行
        ProcessBuilder pb = new ProcessBuilder("wmic", "process", "get", "processid,commandline");
        Process process = pb.start();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.trim().isEmpty() || line.contains("CommandLine")) continue;
                // 格式: "java.exe -jar myapp.jar" 1234
                int lastSpace = line.lastIndexOf(' ');
                if (lastSpace > 0) {
                    String cmdLine = line.substring(0, lastSpace).trim();
                    String pidStr = line.substring(lastSpace).trim();
                    if (cmdLine.toLowerCase().contains(commandLineArg.toLowerCase())) {
                        try {
                            pids.add(Long.parseLong(pidStr));
                        } catch (NumberFormatException e) {
                            // 忽略格式错误
                        }
                    }
                }
            }
        }
        process.waitFor();
        return pids;
    }

    /**
     * Windows平台：终止指定进程ID的进程。
     * 使用 {@code taskkill /F /PID [pid]} 命令强制终止进程。
     */
    private static boolean killProcessWindows(long pid) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder("taskkill", "/F", "/PID", String.valueOf(pid));
        Process process = pb.start();
        int exitCode = process.waitFor();
        return exitCode == 0;
    }

    // POSIX（Linux / macOS）实现
    /**
     * POSIX平台：根据进程名查找进程ID。
     *
     * <p>命令固定为 {@code ps -A -ww -o pid=,comm=}：</p>
     * <ul>
     *   <li>{@code -A} 在两个平台都表示 all processes（macOS 的 {@code -e} 不是这个意思）；</li>
     *   <li>{@code -ww} 防止 macOS 按输出宽度截断；</li>
     *   <li>{@code pid=,comm=} 的等号抑制表头，解析时不需要跳过第一行；</li>
     *   <li>macOS 的 {@code comm} 可能是完整路径，所以同时比较 basename。</li>
     * </ul>
     */
    private static List<Long> findProcessIdsByNamePosix(String processName) throws IOException, InterruptedException {
        return parsePsNameLines(runPs("-A", "-ww", "-o", "pid=,comm="), processName);
    }

    /**
     * POSIX平台：根据命令行参数查找进程ID。
     *
     * <p>使用 {@code ps -A -ww -o pid=,args=}。{@code -ww} 很关键：macOS 在
     * 非终端输出时会截断命令行，导致长路径/靠后的参数匹配不到。</p>
     */
    private static List<Long> findProcessIdsByCommandLinePosix(String commandLineArg)
            throws IOException, InterruptedException {
        return parsePsCommandLineLines(runPs("-A", "-ww", "-o", "pid=,args="), commandLineArg);
    }

    /**
     * POSIX平台：终止指定进程ID的进程。
     * 使用系统自带的 {@code kill -9 [pid]}（macOS 的 /bin/kill 同样支持）。
     */
    private static boolean killProcessPosix(long pid) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder("kill", "-9", String.valueOf(pid));
        Process process = pb.start();
        int exitCode = process.waitFor();
        return exitCode == 0;
    }

    /** 执行 ps 并收集全部输出行。 */
    private static List<String> runPs(String... psArguments) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(psArguments.length + 1);
        command.add("ps");
        for (String argument : psArguments) {
            command.add(argument);
        }

        Process process = new ProcessBuilder(command).start();
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
            }
        }
        process.waitFor();
        return lines;
    }

    /**
     * 解析 {@code ps -o pid=,comm=} 的输出（Linux 与 macOS 兼容）。
     *
     * <p>包级可见是为了让单元测试能在非 macOS 机器上喂 macOS 形态的样例数据。</p>
     *
     * @param lines       ps 输出行
     * @param processName 目标进程名（如 {@code java}）
     * @return 匹配的 pid
     */
    static List<Long> parsePsNameLines(List<String> lines, String processName) {
        List<Long> pids = new ArrayList<>();
        for (String rawLine : lines) {
            if (rawLine == null) {
                continue;
            }
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            String[] parts = line.split("\\s+", 2);
            if (parts.length < 2) {
                continue;
            }
            Long pid = parsePid(parts[0]);
            if (pid == null) {
                continue;
            }
            String name = parts[1].trim();
            String baseName = baseName(name);
            if (baseName.equals(processName) || name.equals(processName) || name.contains(processName)) {
                pids.add(pid);
            }
        }
        return pids;
    }

    /**
     * 解析 {@code ps -o pid=,args=} 的输出（Linux 与 macOS 兼容）。
     *
     * <p>{@code split("\\s+", 2)} 只切第一个空白段，命令行里的空格原样保留。</p>
     */
    static List<Long> parsePsCommandLineLines(List<String> lines, String commandLineArg) {
        List<Long> pids = new ArrayList<>();
        for (String rawLine : lines) {
            if (rawLine == null) {
                continue;
            }
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            String[] parts = line.split("\\s+", 2);
            if (parts.length < 2) {
                continue;
            }
            Long pid = parsePid(parts[0]);
            if (pid == null) {
                continue;
            }
            if (parts[1].contains(commandLineArg)) {
                pids.add(pid);
            }
        }
        return pids;
    }

    private static Long parsePid(String token) {
        try {
            return Long.parseLong(token.trim());
        } catch (NumberFormatException e) {
            // 表头、"PID" 等非数字行：忽略
            return null;
        }
    }

    private static String baseName(String path) {
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    /**
     * 使用 Java 9+ 的 ProcessHandle API 查找进程（更高效，但需要 Java 9+）
     * @param processName 进程名
     * @return 进程 ID 列表
     */
    public static List<Long> findProcessIdsByNameModern(String processName) {
        return ProcessHandle.allProcesses()
                .filter(ph -> ph.info().command().map(cmd -> cmd.contains(processName)).orElse(false))
                .map(ProcessHandle::pid)
                .collect(Collectors.toList());
    }

    /**
     * 使用 Java 9+ 的 ProcessHandle API 终止进程
     * @param pid 进程 ID
     * @return 是否成功终止
     */
    public static boolean killProcessModern(long pid) {
        Optional<ProcessHandle> ph = ProcessHandle.of(pid);
        return ph.map(ProcessHandle::destroy).orElse(false);
    }
}