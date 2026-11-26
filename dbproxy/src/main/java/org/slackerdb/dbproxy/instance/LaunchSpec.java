package org.slackerdb.dbproxy.instance;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 一次实例启动所需的"启动器描述"：java 可执行文件 + 一段固定前缀参数。
 *
 * <p>支持两种形态：</p>
 * <ul>
 *   <li>{@code -jar <dbserver-standalone.jar>} —— 发行包形态；</li>
 *   <li>{@code -cp <classpath> org.slackerdb.dbserver.Main} —— 开发/测试形态
 *       （dbserver 只在本工程的 test classpath 上时使用）。</li>
 * </ul>
 *
 * <p>JVM 参数是<b>每个实例不同</b>的（见 {@link JvmOptions}），所以它不作为本记录的字段，
 * 而是在拼命令行时显式传入；只有 {@code start}/{@code start-daemon} 需要，{@code stop}/{@code status}
 * 这类控制命令刻意保持精简。</p>
 */
public record LaunchSpec(String javaExecutable, List<String> prefixArgs, boolean jarMode, String description) {

    public LaunchSpec {
        prefixArgs = List.copyOf(prefixArgs);
    }

    /** 拼出"启动/停止/查看状态"的完整命令行（不带额外 JVM 参数）。 */
    public List<String> command(String action, Path confFile) {
        return command(action, confFile, List.of());
    }

    /**
     * 拼出完整命令行：{@code java -Dfile.encoding=UTF-8 <jvmOptions...> <prefixArgs...> <action> --conf <conf>}。
     *
     * <p>{@code -Dfile.encoding=UTF-8} 是启动器的基线（控制台/日志编码），放在最前面，
     * 允许被 {@code jvmOptions} 里的同名 {@code -D} 覆盖。</p>
     *
     * @param jvmOptions 要传给子 JVM 的参数；按顺序拼在基线参数之后
     */
    public List<String> command(String action, Path confFile, List<String> jvmOptions) {
        List<String> command = new ArrayList<>();
        command.add(javaExecutable);
        command.add("-Dfile.encoding=UTF-8");
        if (jvmOptions != null) {
            command.addAll(jvmOptions);
        }
        command.addAll(prefixArgs);
        command.add(action);
        command.add("--conf");
        command.add(confFile.toString());
        return command;
    }

    /** 在 {@code start} 之后追加后台运行参数（给 bin/start-daemon 用）。 */
    public List<String> daemonCommand(Path confFile) {
        return daemonCommand(confFile, List.of());
    }

    /** 在 {@code start} 之后追加后台运行参数，并带上 JVM 参数（给 bin/start-daemon 用）。 */
    public List<String> daemonCommand(Path confFile, List<String> jvmOptions) {
        List<String> command = command("start", confFile, jvmOptions);
        command.add("--daemon");
        command.add("true");
        return command;
    }
}
