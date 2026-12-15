package org.slackerdb.installer.internal.target;

import org.slackerdb.installer.internal.i18n.I18n;
import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.SftpException;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 远程 Linux 节点：只用密钥认证、不校验主机指纹（D7），命令走 exec 通道，上传走 SFTP。
 *
 * <p>文件操作用 POSIX 命令实现（{@code test}/{@code mkdir -p}/{@code rm}/{@code mv}），
 * 因此只支持 POSIX 目标；远程 Windows 不在支持范围内（D4）。</p>
 */
public class SshTarget extends AbstractTarget {

    private static final int CONNECT_TIMEOUT_MS = 15_000;

    private final String host;
    private final Session session;
    private final Platform platform;
    private final String user;
    private final Privilege privilege;
    private volatile SystemProbe probe;

    private SshTarget(String host, Session session) {
        this.host = host;
        this.session = session;
        ExecResult uname = exec(List.of("uname", "-s", "-m"), Duration.ofSeconds(20));
        if (!uname.ok()) {
            session.disconnect();
            throw new TargetException(I18n.t("ssh.unknownPlatform", host, uname.err()));
        }
        String[] parts = uname.firstLine().split("\\s+");
        this.platform = Platform.detect(parts[0], parts.length > 1 ? parts[1] : "");
        this.user = exec(List.of("id", "-un"), Duration.ofSeconds(10)).firstLine();
        this.privilege = detectPrivilege();
    }

    /**
     * 连接节点。
     *
     * @param host       主机名或 IP
     * @param port       SSH 端口
     * @param user       用户名
     * @param privateKey 私钥路径（安装器所在机器上）；为空时依次尝试 ~/.ssh/id_ed25519、id_ecdsa、id_rsa
     */
    public static SshTarget connect(String host, int port, String user, String privateKey) {
        JSch.setLogger(null);
        JSch jsch = new JSch();
        try {
            List<Path> keys = keyCandidates(privateKey);
            if (keys.isEmpty()) {
                throw new TargetException(I18n.t("ssh.noKey", host));
            }
            for (Path key : keys) {
                jsch.addIdentity(key.toString());
            }
            Session s = jsch.getSession(user, host, port);
            s.setConfig("StrictHostKeyChecking", "no");
            s.setConfig("PreferredAuthentications", "publickey");
            s.setServerAliveInterval(30_000);
            s.connect(CONNECT_TIMEOUT_MS);
            return new SshTarget(host, s);
        } catch (JSchException e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            if (msg.contains("Auth fail") || msg.contains("Auth cancel")) {
                msg = I18n.t("ssh.authFailed");
            } else if (msg.contains("passphrase")) {
                msg = I18n.t("ssh.passphrase");
            }
            throw new TargetException(I18n.t("ssh.connectFailed", host, msg), e);
        }
    }

    static List<Path> keyCandidates(String privateKey) {
        List<Path> keys = new ArrayList<>();
        if (privateKey != null && !privateKey.isBlank()) {
            Path p = Path.of(expandHome(privateKey));
            if (!Files.isReadable(p)) {
                throw new TargetException(I18n.t("ssh.keyUnreadable", p));
            }
            keys.add(p);
            return keys;
        }
        Path ssh = Path.of(System.getProperty("user.home"), ".ssh");
        for (String n : List.of("id_ed25519", "id_ecdsa", "id_rsa")) {
            Path p = ssh.resolve(n);
            if (Files.isReadable(p)) {
                keys.add(p);
            }
        }
        return keys;
    }

    static String expandHome(String path) {
        if (path.equals("~")) {
            return System.getProperty("user.home");
        }
        if (path.startsWith("~/")) {
            return System.getProperty("user.home") + path.substring(1);
        }
        return path;
    }

    private Privilege detectPrivilege() {
        ExecResult id = exec(List.of("id", "-u"), Duration.ofSeconds(10));
        if (id.ok() && id.out().equals("0")) {
            return Privilege.ROOT;
        }
        return execShell("command -v sudo >/dev/null 2>&1 && sudo -n true", Duration.ofSeconds(15)).ok()
                ? Privilege.SUDO_NOPASSWD : Privilege.USER;
    }

    @Override
    public String name() {
        return host;
    }

    @Override
    public Platform platform() {
        return platform;
    }

    @Override
    public Privilege privilege() {
        return privilege;
    }

    @Override
    public String user() {
        return user;
    }

    @Override
    public ExecResult exec(List<String> command, Duration timeout) {
        return run(Shell.join(command), timeout);
    }

    @Override
    public ExecResult execShell(String script, Duration timeout) {
        return run("sh -c " + Shell.quote(script), timeout);
    }

    private ExecResult run(String commandLine, Duration timeout) {
        ChannelExec ch = null;
        try {
            ch = (ChannelExec) session.openChannel("exec");
            ch.setCommand(commandLine);
            ch.setInputStream(null);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            ch.setOutputStream(out);
            ch.setErrStream(err);
            ch.connect(CONNECT_TIMEOUT_MS);
            long deadline = System.nanoTime() + timeout.toNanos();
            while (!ch.isClosed()) {
                if (System.nanoTime() > deadline) {
                    ch.disconnect();
                    return new ExecResult(-1, out.toString(StandardCharsets.UTF_8),
                            err.toString(StandardCharsets.UTF_8), true);
                }
                Thread.sleep(20);
            }
            return new ExecResult(ch.getExitStatus(), out.toString(StandardCharsets.UTF_8),
                    err.toString(StandardCharsets.UTF_8), false);
        } catch (JSchException e) {
            throw new TargetException(I18n.t("ssh.execFailed", host, e.getMessage()), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ExecResult(-1, "", I18n.t("common.interrupted"), true);
        } finally {
            if (ch != null) {
                ch.disconnect();
            }
        }
    }

    private ChannelSftp sftp() throws JSchException {
        ChannelSftp ch = (ChannelSftp) session.openChannel("sftp");
        ch.connect(CONNECT_TIMEOUT_MS);
        return ch;
    }

    @Override
    public void upload(Path local, String remotePath) {
        mkdirs(TargetPaths.parent(remotePath));
        ChannelSftp ch = null;
        try {
            ch = sftp();
            ch.put(local.toString(), remotePath);
        } catch (JSchException | SftpException e) {
            throw new TargetException(I18n.t("ssh.uploadFailed", host, local, remotePath, e.getMessage()), e);
        } finally {
            if (ch != null) {
                ch.disconnect();
            }
        }
    }

    @Override
    public void writeText(String path, String content) {
        mkdirs(TargetPaths.parent(path));
        String tmp = path + ".tmp-" + System.nanoTime();
        ChannelSftp ch = null;
        try {
            ch = sftp();
            ch.put(new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)), tmp);
        } catch (JSchException | SftpException e) {
            throw new TargetException(I18n.t("ssh.writeFailed", host, path, e.getMessage()), e);
        } finally {
            if (ch != null) {
                ch.disconnect();
            }
        }
        exec(List.of("mv", "-f", tmp, path), Duration.ofSeconds(30)).orThrow(I18n.t("ssh.write", host, path));
    }

    @Override
    public void copy(String from, String to) {
        mkdirs(TargetPaths.parent(to));
        exec(List.of("cp", "-pf", from, to), Duration.ofMinutes(5)).orThrow(I18n.t("ssh.copy", host, from));
    }

    @Override
    public boolean exists(String path) {
        return exec(List.of("test", "-e", path), Duration.ofSeconds(20)).ok()
                || exec(List.of("test", "-L", path), Duration.ofSeconds(20)).ok();
    }

    @Override
    public boolean isDirectory(String path) {
        return exec(List.of("test", "-d", path), Duration.ofSeconds(20)).ok();
    }

    @Override
    public boolean isWritable(String path) {
        String script = "p=" + Shell.quote(path) + "; while [ ! -e \"$p\" ]; do p=$(dirname \"$p\"); done; test -w \"$p\"";
        return execShell(script, Duration.ofSeconds(20)).ok();
    }

    @Override
    public String readText(String path) {
        return exec(List.of("cat", path), Duration.ofMinutes(1)).orThrow(I18n.t("ssh.read", host, path)).stdout();
    }

    @Override
    public void mkdirs(String path) {
        if (path == null || path.isEmpty()) {
            return;
        }
        exec(List.of("mkdir", "-p", path), Duration.ofSeconds(30)).orThrow(I18n.t("ssh.mkdir", host, path));
    }

    @Override
    public void delete(String path) {
        refuseRoot(path);
        String script = "p=" + Shell.quote(path) + "; if [ -d \"$p\" ] && [ ! -L \"$p\" ]; then rmdir \"$p\"; else rm -f \"$p\"; fi";
        execShell(script, Duration.ofSeconds(30)).orThrow(I18n.t("ssh.delete", host, path));
    }

    @Override
    public void deleteRecursive(String path) {
        refuseRoot(path);
        exec(List.of("rm", "-rf", "--", path), Duration.ofMinutes(10)).orThrow(I18n.t("ssh.delete", host, path));
    }

    @Override
    public void move(String from, String to) {
        mkdirs(TargetPaths.parent(to));
        exec(List.of("mv", from, to), Duration.ofMinutes(5)).orThrow(I18n.t("ssh.move", host, from, to));
    }

    @Override
    public List<String> list(String dir) {
        ExecResult r = exec(List.of("ls", "-A1", dir), Duration.ofSeconds(30));
        if (!r.ok()) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (String line : r.stdout().split("\n")) {
            if (!line.isBlank()) {
                names.add(line.strip());
            }
        }
        names.sort(String::compareTo);
        return names;
    }

    @Override
    public SystemProbe probe() {
        SystemProbe pr = probe;
        if (pr == null) {
            pr = new PosixProbe(this);
            probe = pr;
        }
        return pr;
    }

    @Override
    public void close() {
        session.disconnect();
    }
}
