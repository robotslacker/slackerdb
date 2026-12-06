package org.slackerdb.installer.framework.target;

import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/** Windows 本机探测：用 JVM 自身的 API，不依赖 PowerShell。 */
public class WindowsProbe implements SystemProbe {

    private final Target target;

    public WindowsProbe(Target target) {
        this.target = target;
    }

    @Override
    public long freeSpaceBytes(String path) {
        File f = new File(path).getAbsoluteFile();
        while (f != null && !f.exists()) {
            f = f.getParentFile();
        }
        return f == null ? -1 : f.getUsableSpace();
    }

    @Override
    public long totalMemoryBytes() {
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
            return os.getTotalMemorySize();
        }
        return -1;
    }

    @Override
    public boolean isPortListening(int port) {
        try (ServerSocket s = new ServerSocket()) {
            s.setReuseAddress(false);
            s.bind(new InetSocketAddress("0.0.0.0", port));
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    @Override
    public Optional<String> glibcVersion() {
        return Optional.empty();
    }

    @Override
    public OptionalLong openFilesLimit() {
        return OptionalLong.empty();
    }

    @Override
    public boolean isNoexec(String path) {
        return false;
    }

    @Override
    public Optional<String> selinuxMode() {
        return Optional.empty();
    }

    @Override
    public long epochMillis() {
        return System.currentTimeMillis();
    }

    @Override
    public boolean commandExists(String command) {
        return target.exec(List.of("where", command), Duration.ofSeconds(20)).ok();
    }

    @Override
    public boolean canConnect(String host, int port, int timeoutSeconds) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), timeoutSeconds * 1000);
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
