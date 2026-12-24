package org.slackerdb.installer.internal.target;

import java.time.Duration;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 用 POSIX shell 命令探测（本机 Linux/macOS 与远程 Linux 共用）。 */
public class PosixProbe implements SystemProbe {

    private static final Duration T = Duration.ofSeconds(20);
    private static final Pattern VERSION = Pattern.compile("(\\d+\\.\\d+(?:\\.\\d+)?)");

    private final Target target;

    public PosixProbe(Target target) {
        this.target = target;
    }

    private ExecResult sh(String script) {
        return target.execShell(script, T);
    }

    @Override
    public long freeSpaceBytes(String path) {
        ExecResult r = sh("p=" + Shell.quote(path) + "; while [ ! -e \"$p\" ]; do p=$(dirname \"$p\"); done; "
                + "df -Pk \"$p\" | awk 'NR==2{print $4}'");
        try {
            return Long.parseLong(r.firstLine()) * 1024L;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    @Override
    public long totalMemoryBytes() {
        ExecResult r = sh("if [ -r /proc/meminfo ]; then awk '/^MemTotal:/{print $2*1024}' /proc/meminfo; "
                + "else sysctl -n hw.memsize 2>/dev/null; fi");
        try {
            return (long) Double.parseDouble(r.firstLine());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    @Override
    public boolean isPortListening(int port) {
        // Linux 直接读内核的监听表（0A = LISTEN），不依赖 ss、netstat 是否安装
        int code = sh("if [ -r /proc/net/tcp ]; then cat /proc/net/tcp /proc/net/tcp6 2>/dev/null | grep -Eiq '"
                + listening(port) + "'; exit $?; fi; "
                + "netstat -an 2>/dev/null | grep -i listen | awk '{print $4}' | grep -Eq '[:.]" + port + "$' && exit 0; exit 2")
                .exitCode();
        // 没有监听表，netstat 里也没有（可能没安装，或没有权限看到）：不能就此当作空闲，实际连一次
        return code == 0 || (code != 1 && canConnect("127.0.0.1", port, 2));
    }

    /** /proc/net/tcp 中正在监听 {@code port} 的行（grep -Ei 的正则）。 */
    static String listening(int port) {
        return "^ *[0-9]+: [0-9A-F]+:" + String.format("%04X", port) + " [0-9A-F]+:[0-9A-F]+ 0A ";
    }

    @Override
    public Optional<String> glibcVersion() {
        ExecResult r = sh("getconf GNU_LIBC_VERSION 2>/dev/null || (ldd --version 2>&1 | head -1)");
        String line = r.firstLine();
        if (!line.toLowerCase().contains("glibc") && !line.toLowerCase().contains("gnu libc")
                && !line.toLowerCase().contains("gnu c library")) {
            return Optional.empty();
        }
        Matcher m = VERSION.matcher(line.substring(line.toLowerCase().indexOf("glibc") >= 0
                ? line.toLowerCase().indexOf("glibc") : 0));
        String found = null;
        while (m.find()) {
            found = m.group(1);
        }
        return Optional.ofNullable(found);
    }

    @Override
    public OptionalLong openFilesLimit() {
        String v = sh("ulimit -n").firstLine();
        if (v.equalsIgnoreCase("unlimited")) {
            return OptionalLong.of(Long.MAX_VALUE);
        }
        try {
            return OptionalLong.of(Long.parseLong(v));
        } catch (NumberFormatException e) {
            return OptionalLong.empty();
        }
    }

    @Override
    public boolean isNoexec(String path) {
        String q = Shell.quote(path);
        String script = "P=" + q + "; while [ ! -e \"$P\" ]; do P=$(dirname \"$P\"); done; "
                + "if command -v findmnt >/dev/null 2>&1; then findmnt -no OPTIONS --target \"$P\"; "
                + "elif [ -r /proc/mounts ]; then awk -v p=\"$P\" "
                + "'{ if (index(p, $2)==1 && length($2)>l) {l=length($2); o=$4} } END{print o}' /proc/mounts; fi";
        String opts = sh(script).firstLine();
        for (String o : opts.split(",")) {
            if (o.trim().equals("noexec")) {
                return true;
            }
        }
        return false;
    }

    @Override
    public Optional<String> selinuxMode() {
        ExecResult r = sh("command -v getenforce >/dev/null 2>&1 && getenforce");
        return r.ok() && !r.firstLine().isEmpty() ? Optional.of(r.firstLine()) : Optional.empty();
    }

    @Override
    public long epochMillis() {
        String v = sh("date +%s").firstLine();
        try {
            return Long.parseLong(v) * 1000L;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    @Override
    public boolean commandExists(String command) {
        return sh("command -v " + Shell.quote(command) + " >/dev/null 2>&1").ok();
    }

    @Override
    public boolean canConnect(String host, int port, int timeoutSeconds) {
        String h = Shell.quote(host);
        String p = Integer.toString(port);
        String script = "if command -v nc >/dev/null 2>&1; then nc -z -w " + timeoutSeconds + " " + h + " " + p + "; "
                + "elif command -v bash >/dev/null 2>&1; then bash -c 'exec 3<>/dev/tcp/'" + h + "'/" + p + "'; "
                + "else exit 2; fi";
        return target.execShell(script, Duration.ofSeconds(timeoutSeconds + 5L)).ok();
    }
}
