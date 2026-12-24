package org.slackerdb.installer.internal.flow;

import org.slackerdb.installer.Host;
import org.slackerdb.installer.internal.target.ExecResult;
import org.slackerdb.installer.internal.target.Privilege;
import org.slackerdb.installer.internal.target.Target;
import org.slackerdb.installer.internal.target.TargetConnector;

import java.time.Duration;
import java.util.List;

/** {@link Host} 的实现：包装一台已连接的目标机。 */
public final class HostImpl implements Host {

    private final Target target;
    private final java.util.function.Supplier<String> installDir;

    /** @param installDir 取值时才计算：节点连上之后还可以修改程序目录 */
    public HostImpl(Target target, java.util.function.Supplier<String> installDir) {
        this.target = target;
        this.installDir = installDir;
    }

    @Override
    public String installDir() {
        return installDir.get();
    }

    public Target target() {
        return target;
    }

    @Override
    public String name() {
        return target.name();
    }

    @Override
    public boolean isLocal() {
        return TargetConnector.LOCAL.equals(target.name());
    }

    @Override
    public String platform() {
        return target.platform().id();
    }

    @Override
    public boolean isWindows() {
        return target.platform().isWindows();
    }

    @Override
    public boolean isLinux() {
        return target.platform().isLinux();
    }

    @Override
    public String osVersion() {
        return target.osVersion();
    }

    @Override
    public boolean isRoot() {
        Privilege p = target.privilege();
        return p == Privilege.ROOT || p == Privilege.WINDOWS_ADMIN;
    }

    @Override
    public boolean canElevate() {
        return target.privilege().canElevate();
    }

    @Override
    public String user() {
        return target.user();
    }

    @Override
    public boolean exists(String path) {
        return target.exists(path);
    }

    @Override
    public boolean isDirectory(String path) {
        return target.isDirectory(path);
    }

    @Override
    public boolean isEmptyDirectory(String path) {
        return target.isDirectory(path) && target.list(path).isEmpty();
    }

    @Override
    public boolean isWritable(String path) {
        return target.isWritable(path);
    }

    @Override
    public String readText(String path) {
        return target.readText(path);
    }

    @Override
    public List<String> list(String dir) {
        return target.isDirectory(dir) ? target.list(dir) : List.of();
    }

    @Override
    public long freeSpace(String path) {
        return target.probe().freeSpaceBytes(path);
    }

    @Override
    public long totalMemory() {
        return target.probe().totalMemoryBytes();
    }

    @Override
    public boolean isPortInUse(int port) {
        return target.probe().isPortListening(port);
    }

    @Override
    public String connectError(String host, int port) {
        return TcpProbe.connect(this, host, port);
    }

    @Override
    public boolean commandExists(String command) {
        return target.probe().commandExists(command);
    }

    @Override
    public ExecOutput exec(String... command) {
        ExecResult r = target.exec(List.of(command), Duration.ofMinutes(2));
        return new ExecOutput(r.exitCode(), r.stdout(), r.stderr());
    }

    @Override
    public String toString() {
        return name();
    }
}
