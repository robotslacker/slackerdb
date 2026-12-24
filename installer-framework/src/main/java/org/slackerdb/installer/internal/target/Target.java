package org.slackerdb.installer.internal.target;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * 一台目标机。本机安装用 {@link LocalTarget}，远程节点用 {@link SshTarget}；
 * 步骤和检查只面向这个接口，因此同一套代码既能装本机也能装远程。
 *
 * <p>路径参数都是<b>目标机上的路径字符串</b>（用 {@code /} 分隔，Windows 可带盘符）。</p>
 *
 * <p>注意：步骤里不要直接调用这里的写操作，应通过 {@code StepContext.files()}，
 * 这样新建的对象才会记入 Journal、失败时才能被清理。</p>
 */
public interface Target extends AutoCloseable {

    Duration DEFAULT_TIMEOUT = Duration.ofMinutes(2);

    /** 节点名：主机名/IP，本机为 {@code local}。 */
    String name();

    Platform platform();

    Privilege privilege();

    /** 登录用户名（服务默认以它运行）。 */
    String user();

    /** 操作系统版本：Linux 为内核版本（{@code uname -r}），Windows 为 {@code 10.0.19045} 形式；未知为空串。 */
    default String osVersion() {
        return "";
    }

    ExecResult exec(List<String> command, Duration timeout);

    default ExecResult exec(String... command) {
        return exec(List.of(command), DEFAULT_TIMEOUT);
    }

    /** 用目标机 shell 执行一段脚本：POSIX 为 {@code sh -c}，Windows 为 {@code cmd /c}。 */
    ExecResult execShell(String script, Duration timeout);

    default ExecResult execShell(String script) {
        return execShell(script, DEFAULT_TIMEOUT);
    }

    /**
     * 以特权执行：root / Windows 管理员直接执行，免密 sudo 时加 {@code sudo -n}；
     * 没有权限时抛 {@link NoPrivilegeException}。
     */
    ExecResult execPrivileged(List<String> command, Duration timeout);

    ExecResult execPrivilegedShell(String script, Duration timeout);

    /** 把安装器所在机器上的文件传到目标机（本机为复制）。 */
    void upload(Path local, String remotePath);

    void copy(String from, String to);

    boolean exists(String path);

    boolean isDirectory(String path);

    /** 是否是符号链接或 Windows 联接点等重解析点（只在本机目标上判断，远程目标按否处理）。 */
    default boolean isLink(String path) {
        return false;
    }

    /** 路径（或其最近的已存在祖先目录）是否可写。 */
    boolean isWritable(String path);

    String readText(String path);

    void writeText(String path, String content);

    void mkdirs(String path);

    /** 删除文件或空目录；不存在时忽略。 */
    void delete(String path);

    /** 批量删除文件（不删目录）；不存在的忽略。远程目标会合并成少量命令。 */
    default void deleteFiles(List<String> paths) {
        for (String p : paths) {
            if (!isDirectory(p)) {
                delete(p);
            }
        }
    }

    /** 文件的 SHA-256（小写十六进制），用于校验上传结果。 */
    String sha256(String path);

    /**
     * 递归删除；拒绝删除根目录。数据红线由调用方（Journal）把关。
     *
     * <p>内容已经全部删除、只有这个目录本身删不掉时（上级目录不可写，例如 root 预先建好 {@code /opt/产品} 再授权给
     * 安装用户；或者它是挂载点）不算失败，留下空目录。
     */
    void deleteRecursive(String path);

    void move(String from, String to);

    /** 目录下的直接子项名称；目录不存在时返回空列表。 */
    List<String> list(String dir);

    /** 系统信息探测（磁盘、内存、端口、glibc……），供检查项使用。 */
    SystemProbe probe();

    @Override
    void close();
}
