package org.slackerdb.installer.framework.testing;

import org.slackerdb.installer.framework.target.SystemProbe;

import java.util.HashSet;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/** 可设定结果的系统探测（测试用）。默认值代表一台“健康”的 Linux 机器。 */
public class FakeProbe implements SystemProbe {

    public long freeSpace = 100L << 30;
    public long totalMemory = 16L << 30;
    public final Set<Integer> listeningPorts = new HashSet<>();
    public String glibc = "2.35";
    public long openFiles = 65536;
    public boolean tmpNoexec;
    public String selinux;
    public long clockOffsetMillis;
    public final Set<String> missingCommands = new HashSet<>();
    /** 不可达的 host:port；默认全部可达。 */
    public final Set<String> unreachable = new HashSet<>();

    @Override
    public long freeSpaceBytes(String path) {
        return freeSpace;
    }

    @Override
    public long totalMemoryBytes() {
        return totalMemory;
    }

    @Override
    public boolean isPortListening(int port) {
        return listeningPorts.contains(port);
    }

    @Override
    public Optional<String> glibcVersion() {
        return Optional.ofNullable(glibc);
    }

    @Override
    public OptionalLong openFilesLimit() {
        return OptionalLong.of(openFiles);
    }

    @Override
    public boolean isNoexec(String path) {
        return tmpNoexec;
    }

    @Override
    public Optional<String> selinuxMode() {
        return Optional.ofNullable(selinux);
    }

    @Override
    public long epochMillis() {
        return System.currentTimeMillis() + clockOffsetMillis;
    }

    @Override
    public boolean commandExists(String command) {
        return !missingCommands.contains(command);
    }

    @Override
    public boolean canConnect(String host, int port, int timeoutSeconds) {
        return !unreachable.contains(host + ":" + port);
    }
}
