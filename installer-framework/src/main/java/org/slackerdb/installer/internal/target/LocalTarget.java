package org.slackerdb.installer.internal.target;

import org.slackerdb.installer.internal.i18n.I18n;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/** 本机目标：直接用 {@link ProcessBuilder} 和 {@link Files}，不走 SSH。 */
public class LocalTarget extends AbstractTarget {

    private final String name;
    private final Platform platform;
    private volatile Privilege privilege;
    private volatile SystemProbe probe;

    public LocalTarget() {
        this("local", Platform.local(), null);
    }

    /** 供测试替身使用：可以指定平台和权限（{@code privilege} 为 null 时自动探测）。 */
    protected LocalTarget(String name, Platform platform, Privilege privilege) {
        this.name = name;
        this.platform = platform;
        this.privilege = privilege;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public Platform platform() {
        return platform;
    }

    @Override
    public Privilege privilege() {
        Privilege p = privilege;
        if (p == null) {
            p = detectPrivilege();
            privilege = p;
        }
        return p;
    }

    private Privilege detectPrivilege() {
        if (Platform.local().isWindows()) {
            return exec(List.of("net", "session"), Duration.ofSeconds(20)).ok()
                    ? Privilege.WINDOWS_ADMIN : Privilege.WINDOWS_USER;
        }
        ExecResult id = exec(List.of("id", "-u"), Duration.ofSeconds(10));
        if (id.ok() && id.out().equals("0")) {
            return Privilege.ROOT;
        }
        ExecResult sudo = execShell("command -v sudo >/dev/null 2>&1 && sudo -n true", Duration.ofSeconds(10));
        return sudo.ok() ? Privilege.SUDO_NOPASSWD : Privilege.USER;
    }

    @Override
    public String user() {
        return System.getProperty("user.name");
    }

    @Override
    public ExecResult exec(List<String> command, Duration timeout) {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectInput(ProcessBuilder.Redirect.from(nullDevice()));
        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            return new ExecResult(127, "", I18n.t("target.cannotExec", command.getFirst(), e.getMessage()), false);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Thread tOut = pump(process.getInputStream(), out);
        Thread tErr = pump(process.getErrorStream(), err);
        boolean finished;
        try {
            finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
            tOut.join(5000);
            tErr.join(5000);
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            return new ExecResult(-1, out.toString(StandardCharsets.UTF_8), I18n.t("common.interrupted"), true);
        }
        return new ExecResult(finished ? process.exitValue() : -1,
                out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8), !finished);
    }

    private static java.io.File nullDevice() {
        return new java.io.File(Platform.local().isWindows() ? "NUL" : "/dev/null");
    }

    private static Thread pump(InputStream in, ByteArrayOutputStream sink) {
        Thread t = new Thread(() -> {
            try (in) {
                in.transferTo(sink);
            } catch (IOException ignored) {
                // 进程被强制结束时流会断开
            }
        }, "local-exec-pump");
        t.setDaemon(true);
        t.start();
        return t;
    }

    @Override
    public ExecResult execShell(String script, Duration timeout) {
        if (Platform.local().isWindows()) {
            return exec(List.of("cmd.exe", "/c", script), timeout);
        }
        return exec(List.of("sh", "-c", script), timeout);
    }

    protected Path p(String path) {
        return Path.of(path);
    }

    @Override
    public void upload(Path local, String remotePath) {
        try {
            Path dest = p(remotePath);
            if (dest.getParent() != null) {
                Files.createDirectories(dest.getParent());
            }
            Files.copy(local, dest, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new TargetException(I18n.t("target.copyFailed", local, remotePath, e.getMessage()), e);
        }
    }

    @Override
    public void copy(String from, String to) {
        upload(p(from), to);
    }

    @Override
    public boolean exists(String path) {
        return Files.exists(p(path));
    }

    @Override
    public boolean isDirectory(String path) {
        return Files.isDirectory(p(path));
    }

    @Override
    public boolean isWritable(String path) {
        Path cur = p(path).toAbsolutePath();
        while (cur != null && !Files.exists(cur)) {
            cur = cur.getParent();
        }
        if (cur == null || !Files.isDirectory(cur)) {
            return false;
        }
        // Files.isWritable 在 Windows 上按 ACL 判断，受限令牌、低完整性级别或继承的 DENY
        // 规则下会和实际能否写入不一致（测试沙箱里就出现过“能创建文件却报告不可写”）。
        // 直接建一个探针文件再删掉，才能得到真实结果。
        Path probe = cur.resolve(".installer-write-test-" + ProcessHandle.current().pid()
                + "-" + System.nanoTime());
        try {
            Files.createFile(probe);
            return true;
        } catch (IOException | SecurityException e) {
            return false;
        } finally {
            try {
                Files.deleteIfExists(probe);
            } catch (IOException | SecurityException ignored) {
                // 探针清理失败不影响判断结果
            }
        }
    }

    @Override
    public String readText(String path) {
        try {
            return Files.readString(p(path), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new TargetException(I18n.t("target.readFailed", path, e.getMessage()), e);
        }
    }

    @Override
    public void writeText(String path, String content) {
        try {
            Path dest = p(path);
            if (dest.getParent() != null) {
                Files.createDirectories(dest.getParent());
            }
            Path tmp = dest.resolveSibling(dest.getFileName() + ".tmp-" + ProcessHandle.current().pid());
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new TargetException(I18n.t("target.writeFailed", path, e.getMessage()), e);
        }
    }

    @Override
    public void mkdirs(String path) {
        try {
            Files.createDirectories(p(path));
        } catch (IOException e) {
            throw new TargetException(I18n.t("target.mkdirFailed", path, e.getMessage()), e);
        }
    }

    @Override
    public void delete(String path) {
        refuseRoot(path);
        try {
            deleteOne(p(path));
        } catch (IOException e) {
            throw new TargetException(I18n.t("target.deleteFailed", path, e.getMessage()), e);
        }
    }

    @Override
    public void deleteRecursive(String path) {
        refuseRoot(path);
        Path root = p(path);
        if (!Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> all = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path x : all) {
                deleteOne(x);
            }
        } catch (IOException | UncheckedIOException e) {
            throw new TargetException(I18n.t("target.deleteFailed", path, e.getMessage()), e);
        }
    }

    /** 删除一个路径；Windows 上先去掉只读属性（tar 解压出来的 0444 文件会带这个属性）。 */
    private static void deleteOne(Path path) throws IOException {
        if (Platform.local().isWindows() && Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.setAttribute(path, "dos:readonly", false, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            } catch (IOException | UnsupportedOperationException | IllegalArgumentException ignored) {
                // 属性不可改时让下面的 delete 报出真实原因
            }
        }
        Files.deleteIfExists(path);
    }

    @Override
    public void move(String from, String to) {
        try {
            Path dest = p(to);
            if (dest.getParent() != null) {
                Files.createDirectories(dest.getParent());
            }
            Files.move(p(from), dest);
        } catch (IOException e) {
            throw new TargetException(I18n.t("target.moveFailed", from, to, e.getMessage()), e);
        }
    }

    @Override
    public List<String> list(String dir) {
        Path d = p(dir);
        if (!Files.isDirectory(d)) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(d)) {
            for (Path x : ds) {
                names.add(x.getFileName().toString());
            }
        } catch (IOException e) {
            throw new TargetException(I18n.t("target.listFailed", dir, e.getMessage()), e);
        }
        names.sort(String::compareTo);
        return names;
    }

    @Override
    public SystemProbe probe() {
        SystemProbe pr = probe;
        if (pr == null) {
            pr = Platform.local().isWindows() ? new WindowsProbe(this) : new PosixProbe(this);
            probe = pr;
        }
        return pr;
    }

    @Override
    public void close() {
        // 本机无连接需要释放
    }
}
