package org.slackerdb.installer.internal.target;

import org.slackerdb.installer.internal.i18n.I18n;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.LinkOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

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
    public String osVersion() {
        // 测试替身可能冒充别的操作系统：那时本机的版本号没有意义
        return platform.os().equals(Platform.local().os()) ? System.getProperty("os.version", "") : "";
    }

    @Override
    public String sha256(String path) {
        return org.slackerdb.installer.internal.payload.PayloadStore.sha256(p(path));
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
                killTree(process);
                process.waitFor(5, TimeUnit.SECONDS);
            }
            tOut.join(5000);
            tErr.join(5000);
        } catch (InterruptedException e) {
            killTree(process);
            Thread.currentThread().interrupt();
            return new ExecResult(-1, TextCodec.decodeText(out.toByteArray()), I18n.t("common.interrupted"), true);
        }
        return new ExecResult(finished ? process.exitValue() : -1,
                TextCodec.decodeText(out.toByteArray()), TextCodec.decodeText(err.toByteArray()), !finished);
    }

    /**
     * 结束整个进程树。{@code cmd /c} 启动的孙进程不会随父进程退出，所以先取得全部后代的快照
     * （父进程结束后就枚举不到了），先杀后代再杀自己。
     */
    static void killTree(Process process) {
        List<ProcessHandle> descendants = process.descendants().toList();
        descendants.forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        if (Platform.local().isWindows()) {
            // 兜底：快照之后才被创建的子进程
            try {
                new ProcessBuilder("taskkill", "/F", "/T", "/PID", Long.toString(process.pid()))
                        .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
                        .waitFor(10, TimeUnit.SECONDS);
            } catch (IOException ignored) {
                // taskkill 不可用时只能依赖上面的快照
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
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
        // 用 createTempFile 生成唯一名字：onEachHost 会并行检查多个节点，固定名字可能撞车。
        Path probe = null;
        try {
            probe = Files.createTempFile(cur, ".installer-write-test-", ".tmp");
            return true;
        } catch (IOException | SecurityException e) {
            return false;
        } finally {
            if (probe != null) {
                try {
                    Files.deleteIfExists(probe);
                } catch (IOException | SecurityException ignored) {
                    // 探针清理失败不影响判断结果
                }
            }
        }
    }

    @Override
    public String readText(String path) {
        try {
            return TextCodec.decodeText(Files.readAllBytes(p(path)));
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
            // 已有文件沿用原编码（如 GBK），否则非 ASCII 内容会被改坏
            TextCodec.Decoded old = Files.isRegularFile(dest)
                    ? TextCodec.decode(Files.readAllBytes(dest))
                    : new TextCodec.Decoded("", StandardCharsets.UTF_8, false);
            Files.write(tmp, TextCodec.encode(content, old.charset(), old.bom()));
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
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            deleteTree(root);
        } catch (IOException | UncheckedIOException e) {
            if (isEmptyDirectory(root)) {
                return;
            }
            throw new TargetException(I18n.t("target.deleteFailed", path, e.getMessage()), e);
        }
    }

    /** 内容已经删完、只剩目录本身：见 {@link Target#deleteRecursive}。 */
    private static boolean isEmptyDirectory(Path dir) {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            return !ds.iterator().hasNext();
        } catch (IOException e) {
            return false;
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

    /**
     * 递归删除，但绝不进入符号链接、Windows 联接点（junction）等重解析点：这类对象只删除链接本身，
     * 不碰它指向的内容（{@code Files.walk} 会穿过联接点，把别处的文件一起删掉）。
     */
    private static void deleteTree(Path p) throws IOException {
        BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (a.isDirectory() && !a.isSymbolicLink() && !a.isOther()) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(p)) {
                for (Path child : ds) {
                    deleteTree(child);
                }
            }
        }
        deleteOne(p);
    }

    @Override
    public boolean isLink(String path) {
        try {
            BasicFileAttributes a = Files.readAttributes(p(path), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return a.isSymbolicLink() || a.isOther();
        } catch (IOException e) {
            return false;
        }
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
