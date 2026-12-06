package org.slackerdb.installer.framework.target;

import java.util.Optional;
import java.util.OptionalLong;

/** 目标机系统信息探测。只读，不修改目标机；探测失败时返回空值，由检查项决定如何处理。 */
public interface SystemProbe {

    /** 路径（或其最近的已存在祖先）所在文件系统的可用字节数；探测失败为 -1。 */
    long freeSpaceBytes(String path);

    /** 物理内存字节数；探测失败为 -1。 */
    long totalMemoryBytes();

    /** 本机是否有进程在监听该 TCP 端口。 */
    boolean isPortListening(int port);

    /** glibc 版本，如 {@code 2.28}；非 glibc 系统为空。 */
    Optional<String> glibcVersion();

    /** {@code ulimit -n}；unlimited 时为 {@link Long#MAX_VALUE}，无法探测为空。 */
    OptionalLong openFilesLimit();

    /** 路径所在挂载点是否带 noexec。 */
    boolean isNoexec(String path);

    /** SELinux 状态：Enforcing / Permissive / Disabled；没有 SELinux 为空。 */
    Optional<String> selinuxMode();

    /** 目标机当前时间（毫秒），用于时钟偏差检查。 */
    long epochMillis();

    boolean commandExists(String command);

    /** 从目标机发起 TCP 连接测试。 */
    boolean canConnect(String host, int port, int timeoutSeconds);
}
