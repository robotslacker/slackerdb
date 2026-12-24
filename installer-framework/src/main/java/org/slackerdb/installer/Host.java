package org.slackerdb.installer;

import java.util.List;

/**
 * 一台目标机。本机模式下是运行安装程序的机器；集群模式下是一个节点（Linux 或 Windows 10+，框架通过 SSH 访问，产品代码不需要关心）。
 *
 * <p>页面的检查回调（如 {@code checkAccess(Host, dir)}）会在每台目标机上各调一次。只读操作，不要修改目标机。</p>
 */
public interface Host {

    /** 节点名；本机为 {@code local}。 */
    String name();

    boolean isLocal();

    /** 程序目录：节点自己的（{@link Node#dir()}），没有时是 {@code install.dir}。 */
    String installDir();

    /** 平台标识，如 {@code linux-x64}、{@code windows-x64}。 */
    String platform();

    boolean isWindows();

    boolean isLinux();

    /** 操作系统版本：Linux 为内核版本，Windows 为 {@code 10.0.19045} 形式（本机 Windows 只有 {@code 10.0}）；未知为空串。 */
    String osVersion();

    /** 以 root（Linux）或管理员（Windows）运行。 */
    boolean isRoot();

    /** 能否执行需要 root/管理员的操作（root、免密 sudo 或管理员）。不能时框架会把这些操作写入 root 脚本。 */
    boolean canElevate();

    /** 登录/运行用户名。 */
    String user();

    boolean exists(String path);

    boolean isDirectory(String path);

    /** 目录存在且为空。 */
    boolean isEmptyDirectory(String path);

    /** 路径可写；路径不存在时看最近的已存在上级目录能否创建它。 */
    boolean isWritable(String path);

    String readText(String path);

    /** 目录下的文件名；目录不存在时为空。 */
    List<String> list(String dir);

    /** 路径所在文件系统的剩余空间（字节）；路径不存在时看最近的已存在上级。 */
    long freeSpace(String path);

    /** 物理内存总量（字节）。 */
    long totalMemory();

    /** 本机是否已有进程监听这个 TCP 端口。 */
    boolean isPortInUse(int port);

    /** 从这台机器上连接 {@code host:port}（TCP，最多等 5 秒）：能连上返回 null，否则返回原因。节点上没有可用的工具时不误报，返回 null。 */
    String connectError(String host, int port);

    boolean commandExists(String command);

    /** 执行一条只读命令（不要用它修改目标机，修改请放在安装动作里）。 */
    ExecOutput exec(String... command);

    /** 命令执行结果。 */
    record ExecOutput(int exitCode, String stdout, String stderr) {
        public boolean ok() {
            return exitCode == 0;
        }
    }
}
