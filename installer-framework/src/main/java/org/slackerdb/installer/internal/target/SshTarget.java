package org.slackerdb.installer.internal.target;

import org.slackerdb.installer.internal.i18n.I18n;
import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.SftpException;
import com.jcraft.jsch.UIKeyboardInteractive;
import com.jcraft.jsch.UserInfo;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 远程节点：Linux，或开启了 OpenSSH Server 的 Windows 10+。命令走 exec 通道，上传走 SFTP；不校验主机指纹（D7）。
 *
 * <p>认证：密钥（可带口令）和/或密码。两者都给时先试密钥。</p>
 *
 * <p>平台在连接时探测：{@code uname} 成功就是 POSIX，文件操作用 {@code test}/{@code mkdir -p}/{@code rm}/{@code mv}；
 * 否则用 PowerShell 探测 Windows，之后每条命令都包成 {@code powershell -EncodedCommand}（见 {@link PowerShell}），
 * {@link #execShell} 用 {@code cmd.exe /c}，与本机 Windows 的 {@link LocalTarget} 一致。</p>
 */
public class SshTarget extends AbstractTarget {

    private static final int CONNECT_TIMEOUT_MS = 15_000;

    /** 连接参数。{@code password}、{@code privateKey}、{@code passphrase} 可以为空。 */
    public record Credentials(String user, String password, String privateKey, String passphrase) {

        public Credentials {
            password = blankToNull(password);
            privateKey = blankToNull(privateKey);
            passphrase = blankToNull(passphrase);
        }

        public static Credentials key(String user, String privateKey) {
            return new Credentials(user, null, privateKey, null);
        }

        private static String blankToNull(String s) {
            return s == null || s.isBlank() ? null : s;
        }

        @Override
        public String toString() {
            return "Credentials[user=" + user + ", password=" + (password == null ? "-" : "***")
                    + ", privateKey=" + privateKey + ", passphrase=" + (passphrase == null ? "-" : "***") + "]";
        }
    }

    private final String host;
    private final Session session;
    private final Platform platform;
    private final String user;
    private final Privilege privilege;
    private final String osVersion;
    private final boolean windows;
    /** Windows：远程临时目录（放过长的脚本）。 */
    private final String remoteTemp;
    private volatile SystemProbe probe;

    private SshTarget(String host, Session session) {
        this.host = host;
        this.session = session;
        ExecResult uname = run("uname -s -m -r", Duration.ofSeconds(20));
        String[] parts = uname.ok() ? uname.firstLine().split("\\s+") : new String[0];
        if (parts.length > 0 && !isWindowsUnixLayer(parts[0])) {
            this.windows = false;
            this.platform = Platform.detect(parts[0], parts.length > 2 ? parts[2] : "");
            this.osVersion = parts.length > 1 ? parts[1] : "";
            this.user = exec(List.of("id", "-un"), Duration.ofSeconds(10)).firstLine();
            this.privilege = detectPosixPrivilege();
            this.remoteTemp = "/tmp";
            return;
        }
        // 不是 POSIX（或是 Windows 上装的 Git Bash / Cygwin 提供的 uname）：按 Windows 探测
        String script = String.join("\n",
                "$v = [Environment]::OSVersion.Version",
                "$id = [Security.Principal.WindowsIdentity]::GetCurrent()",
                "$admin = (New-Object Security.Principal.WindowsPrincipal $id).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)",
                "$arch = $env:PROCESSOR_ARCHITEW6432; if (-not $arch) { $arch = $env:PROCESSOR_ARCHITECTURE }",
                "[Console]::Out.WriteLine('windows|' + $arch + '|' + $v.Major + '.' + $v.Minor + '.' + $v.Build + '|' "
                        + "+ $env:USERNAME + '|' + $admin + '|' + [IO.Path]::GetTempPath())");
        ExecResult r = run(PowerShell.encodedCommand(PowerShell.wrap(script)), Duration.ofSeconds(60));
        String[] w = r.ok() ? r.firstLine().split("\\|", -1) : new String[0];
        if (w.length < 6 || !w[0].equals("windows")) {
            session.disconnect();
            String why = uname.ok() ? uname.firstLine() : uname.err();
            throw new TargetException(I18n.t("ssh.unknownPlatform", host, why + " " + PowerShell.cleanStderr(r.err())));
        }
        this.windows = true;
        this.platform = Platform.detect("windows", w[1]);
        this.osVersion = w[2];
        this.user = w[3];
        this.privilege = Boolean.parseBoolean(w[4].trim()) ? Privilege.WINDOWS_ADMIN : Privilege.WINDOWS_USER;
        this.remoteTemp = TargetPaths.normalize(w[5].strip().replace('\\', '/'));
    }

    private static boolean isWindowsUnixLayer(String unameS) {
        String s = unameS.toUpperCase(Locale.ROOT);
        return s.startsWith("MINGW") || s.startsWith("MSYS") || s.startsWith("CYGWIN");
    }

    /** 只用密钥连接（保留给已有调用方）。 */
    public static SshTarget connect(String host, int port, String user, String privateKey) {
        return connect(host, port, Credentials.key(user, privateKey));
    }

    /**
     * 连接节点。
     *
     * @param host 主机名或 IP
     * @param port SSH 端口
     * @param c    认证信息：给了密码且没给私钥时只用密码；没给密码时私钥为空则依次尝试
     *             ~/.ssh/id_ed25519、id_ecdsa、id_rsa
     */
    public static SshTarget connect(String host, int port, Credentials c) {
        JSch.setLogger(null);
        JSch jsch = new JSch();
        try {
            List<Path> keys = c.password() != null && c.privateKey() == null ? List.of() : keyCandidates(c.privateKey());
            if (keys.isEmpty() && c.password() == null) {
                throw new TargetException(I18n.t("ssh.noKey", host));
            }
            for (Path key : keys) {
                if (c.passphrase() != null) {
                    jsch.addIdentity(key.toString(), c.passphrase());
                } else {
                    jsch.addIdentity(key.toString());
                }
            }
            Session s = jsch.getSession(c.user(), host, port);
            s.setConfig("StrictHostKeyChecking", "no");
            List<String> methods = new ArrayList<>();
            if (!keys.isEmpty()) {
                methods.add("publickey");
            }
            if (c.password() != null) {
                s.setPassword(c.password());
                s.setUserInfo(new PasswordInfo(c.password()));
                methods.add("password");
                methods.add("keyboard-interactive");
            }
            s.setConfig("PreferredAuthentications", String.join(",", methods));
            s.setServerAliveInterval(30_000);
            s.connect(CONNECT_TIMEOUT_MS);
            return new SshTarget(host, s);
        } catch (JSchException e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            if (msg.contains("Auth fail") || msg.contains("Auth cancel")) {
                msg = I18n.t(c.password() != null ? "ssh.authFailedPassword" : "ssh.authFailed");
            } else if (msg.contains("passphrase") || msg.contains("invalid privatekey")) {
                msg = I18n.t("ssh.passphrase");
            }
            throw new TargetException(I18n.t("ssh.connectFailed", host, msg), e);
        }
    }

    /** keyboard-interactive 认证（部分 sshd 只开了这一种“密码”方式）：每个提示都答密码。 */
    private record PasswordInfo(String password) implements UserInfo, UIKeyboardInteractive {
        @Override
        public String getPassphrase() {
            return null;
        }

        @Override
        public String getPassword() {
            return password;
        }

        @Override
        public boolean promptPassword(String message) {
            return true;
        }

        @Override
        public boolean promptPassphrase(String message) {
            return false;
        }

        @Override
        public boolean promptYesNo(String message) {
            return true;
        }

        @Override
        public void showMessage(String message) {
            // 无界面
        }

        @Override
        public String[] promptKeyboardInteractive(String destination, String name, String instruction,
                                                  String[] prompt, boolean[] echo) {
            String[] answers = new String[prompt.length];
            java.util.Arrays.fill(answers, password);
            return answers;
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

    private Privilege detectPosixPrivilege() {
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
    public String osVersion() {
        return osVersion;
    }

    // ------------------------------------------------------------------ 命令

    @Override
    public ExecResult exec(List<String> command, Duration timeout) {
        if (windows) {
            return ps(PowerShell.startProcess(command.getFirst(), PowerShell.joinArgs(command.subList(1, command.size())),
                    timeout.toMillis()), timeout.plusSeconds(30));
        }
        return run(Shell.join(command), timeout);
    }

    @Override
    public ExecResult execShell(String script, Duration timeout) {
        if (windows) {
            // /s：cmd 去掉最外层引号，其余原样作为命令行（与本机 LocalTarget 的 cmd.exe /c 一致）
            return ps(PowerShell.startProcess("cmd.exe", "/d /s /c \"" + script + "\"", timeout.toMillis()),
                    timeout.plusSeconds(30));
        }
        return run("sh -c " + Shell.quote(script), timeout);
    }

    /** Windows：执行一段 PowerShell 脚本（已含前导与异常处理）。 */
    ExecResult ps(String body, Duration timeout) {
        String script = PowerShell.wrap(body);
        String inline = PowerShell.encodedCommand(script);
        ExecResult r;
        if (inline.length() <= PowerShell.MAX_INLINE_COMMAND) {
            r = run(inline, timeout);
        } else {
            // 太长放不进一条 cmd 命令行：上传成 .ps1（带 BOM，5.1 才按 UTF-8 读）再执行，执行完删除
            String file = TargetPaths.join(remoteTemp, "installer-" + System.nanoTime() + ".ps1");
            byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
            byte[] body8 = script.getBytes(StandardCharsets.UTF_8);
            byte[] all = new byte[bom.length + body8.length];
            System.arraycopy(bom, 0, all, 0, bom.length);
            System.arraycopy(body8, 0, all, bom.length, body8.length);
            sftpPut(all, file);
            try {
                r = run(PowerShell.fileCommand(file), timeout);
            } finally {
                run(PowerShell.encodedCommand(PowerShell.wrap(
                        "[IO.File]::Delete(" + PowerShell.literal(file) + ")")), Duration.ofSeconds(30));
            }
        }
        String err = PowerShell.cleanStderr(r.stderr());
        boolean timedOut = r.timedOut() || err.contains(PowerShell.TIMEOUT_MARKER);
        if (timedOut) {
            err = err.replace(PowerShell.TIMEOUT_MARKER, "").strip();
        }
        return new ExecResult(r.exitCode(), r.stdout(), err, timedOut);
    }

    /** Windows：执行脚本，失败抛异常。 */
    private ExecResult psOrThrow(String body, Duration timeout, String description) {
        return ps(body, timeout).orThrow(description);
    }

    private static String lit(String path) {
        return PowerShell.literal(path.replace('/', '\\'));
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

    // ------------------------------------------------------------------ SFTP

    private ChannelSftp sftp() throws JSchException {
        ChannelSftp ch = (ChannelSftp) session.openChannel("sftp");
        ch.connect(CONNECT_TIMEOUT_MS);
        return ch;
    }

    private String sftpPath(String path) {
        return windows ? PowerShell.sftpPath(path) : path;
    }

    private void sftpPut(byte[] content, String remotePath) {
        ChannelSftp ch = null;
        try {
            ch = sftp();
            ch.put(new ByteArrayInputStream(content), sftpPath(remotePath));
        } catch (JSchException | SftpException e) {
            throw new TargetException(I18n.t("ssh.writeFailed", host, remotePath, e.getMessage()), e);
        } finally {
            if (ch != null) {
                ch.disconnect();
            }
        }
    }

    private byte[] sftpGet(String remotePath) {
        ChannelSftp ch = null;
        try {
            ch = sftp();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ch.get(sftpPath(remotePath), out);
            return out.toByteArray();
        } catch (JSchException | SftpException e) {
            throw new TargetException(I18n.t("ssh.read", host, remotePath) + ": " + e.getMessage(), e);
        } finally {
            if (ch != null) {
                ch.disconnect();
            }
        }
    }

    @Override
    public void upload(Path local, String remotePath) {
        mkdirs(TargetPaths.parent(remotePath));
        ChannelSftp ch = null;
        try {
            ch = sftp();
            ch.put(local.toString(), sftpPath(remotePath));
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
        if (windows) {
            // 与本机 Windows 一致：已有文件沿用原编码（如 GBK）和 BOM
            TextCodec.Decoded old = isFile(path) ? TextCodec.decode(sftpGet(path))
                    : new TextCodec.Decoded("", StandardCharsets.UTF_8, false);
            sftpPut(TextCodec.encode(content, old.charset(), old.bom()), tmp);
            psOrThrow("Move-Item -LiteralPath " + lit(tmp) + " -Destination " + lit(path) + " -Force",
                    Duration.ofSeconds(30), I18n.t("ssh.write", host, path));
            return;
        }
        sftpPut(content.getBytes(StandardCharsets.UTF_8), tmp);
        exec(List.of("mv", "-f", tmp, path), Duration.ofSeconds(30)).orThrow(I18n.t("ssh.write", host, path));
    }

    @Override
    public String readText(String path) {
        if (windows) {
            return TextCodec.decodeText(sftpGet(path));
        }
        return exec(List.of("cat", path), Duration.ofMinutes(1)).orThrow(I18n.t("ssh.read", host, path)).stdout();
    }

    // ------------------------------------------------------------------ 文件

    private boolean isFile(String path) {
        return ps("if ([IO.File]::Exists(" + lit(path) + ")) { exit 0 } else { exit 1 }", Duration.ofSeconds(20)).ok();
    }

    @Override
    public void copy(String from, String to) {
        mkdirs(TargetPaths.parent(to));
        if (windows) {
            psOrThrow("[IO.File]::Copy(" + lit(from) + ", " + lit(to) + ", $true)", Duration.ofMinutes(5),
                    I18n.t("ssh.copy", host, from));
            return;
        }
        exec(List.of("cp", "-pf", from, to), Duration.ofMinutes(5)).orThrow(I18n.t("ssh.copy", host, from));
    }

    @Override
    public boolean exists(String path) {
        if (windows) {
            // Get-Item -Force：隐藏文件、指向不存在目标的链接也算存在
            return ps("try { $null = Get-Item -LiteralPath " + lit(path) + " -Force -ErrorAction Stop; exit 0 } catch { exit 1 }",
                    Duration.ofSeconds(20)).ok();
        }
        return exec(List.of("test", "-e", path), Duration.ofSeconds(20)).ok()
                || exec(List.of("test", "-L", path), Duration.ofSeconds(20)).ok();
    }

    @Override
    public boolean isDirectory(String path) {
        if (windows) {
            return ps("if ([IO.Directory]::Exists(" + lit(path) + ")) { exit 0 } else { exit 1 }", Duration.ofSeconds(20)).ok();
        }
        return exec(List.of("test", "-d", path), Duration.ofSeconds(20)).ok();
    }

    @Override
    public boolean isLink(String path) {
        if (windows) {
            return ps("try { $i = Get-Item -LiteralPath " + lit(path) + " -Force -ErrorAction Stop } catch { exit 1 }\n"
                    + "if ($i.Attributes -band [IO.FileAttributes]::ReparsePoint) { exit 0 } else { exit 1 }",
                    Duration.ofSeconds(20)).ok();
        }
        return exec(List.of("test", "-L", path), Duration.ofSeconds(20)).ok();
    }

    @Override
    public boolean isWritable(String path) {
        if (windows) {
            // 和本机一样：真的建一个探针文件再删掉，ACL 判断不可靠
            String script = String.join("\n",
                    "$p = " + lit(path),
                    "while ($p -and -not (Test-Path -LiteralPath $p)) { $p = Split-Path -Parent $p }",
                    "if (-not $p -or -not [IO.Directory]::Exists($p)) { exit 1 }",
                    "$f = Join-Path $p ('.installer-write-test-' + [Guid]::NewGuid().ToString('N') + '.tmp')",
                    "try { [IO.File]::WriteAllBytes($f, [byte[]]@()); [IO.File]::Delete($f); exit 0 } catch { exit 1 }");
            return ps(script, Duration.ofSeconds(20)).ok();
        }
        String script = "p=" + Shell.quote(path) + "; while [ ! -e \"$p\" ]; do p=$(dirname \"$p\"); done; test -w \"$p\"";
        return execShell(script, Duration.ofSeconds(20)).ok();
    }

    @Override
    public void mkdirs(String path) {
        if (path == null || path.isEmpty()) {
            return;
        }
        if (windows) {
            psOrThrow("$null = [IO.Directory]::CreateDirectory(" + lit(path) + ")", Duration.ofSeconds(30),
                    I18n.t("ssh.mkdir", host, path));
            return;
        }
        exec(List.of("mkdir", "-p", path), Duration.ofSeconds(30)).orThrow(I18n.t("ssh.mkdir", host, path));
    }

    /** Windows：删除一个文件或空目录（链接只删链接本身）；不存在时忽略。去掉只读属性（tar 解压出的 0444 文件）。 */
    private static final String WIN_DELETE_ONE = String.join("\n",
            "function Remove-One([string]$p) {",
            "  if ([IO.Directory]::Exists($p)) { [IO.Directory]::Delete($p, $false); return }",
            "  if ([IO.File]::Exists($p)) { [IO.File]::SetAttributes($p, [IO.FileAttributes]::Normal); [IO.File]::Delete($p) }",
            "}");

    /** Windows：递归删除，不进入重解析点（符号链接、联接点只删链接本身，不碰指向的内容）。 */
    private static final String WIN_DELETE_TREE = String.join("\n",
            "function Remove-Tree([IO.FileSystemInfo]$i) {",
            "  $link = ($i.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0",
            "  if ($i -is [IO.DirectoryInfo]) {",
            "    if (-not $link) { foreach ($c in $i.EnumerateFileSystemInfos()) { Remove-Tree $c } }",
            "    [IO.Directory]::Delete($i.FullName, $false)",
            "  } else {",
            "    $i.Attributes = [IO.FileAttributes]::Normal",
            "    $i.Delete()",
            "  }",
            "}");

    @Override
    public void delete(String path) {
        refuseRoot(path);
        if (windows) {
            psOrThrow(WIN_DELETE_ONE + "\nRemove-One " + lit(path), Duration.ofSeconds(30), I18n.t("ssh.delete", host, path));
            return;
        }
        String script = "p=" + Shell.quote(path) + "; if [ -d \"$p\" ] && [ ! -L \"$p\" ]; then rmdir \"$p\"; else rm -f \"$p\"; fi";
        execShell(script, Duration.ofSeconds(30)).orThrow(I18n.t("ssh.delete", host, path));
    }

    @Override
    public void deleteFiles(List<String> paths) {
        if (paths.isEmpty()) {
            return;
        }
        paths.forEach(AbstractTarget::refuseRoot);
        for (int i = 0; i < paths.size(); i += 200) {
            List<String> batch = paths.subList(i, Math.min(paths.size(), i + 200));
            if (windows) {
                psOrThrow(WIN_DELETE_ONE + "\nforeach ($p in " + PowerShell.array(batch.stream().map(s -> s.replace('/', '\\')).toList())
                        + ") { if (-not [IO.Directory]::Exists($p)) { Remove-One $p } }", Duration.ofMinutes(5),
                        I18n.t("ssh.delete", host, batch.getFirst()));
            } else {
                List<String> cmd = new ArrayList<>(List.of("rm", "-f", "--"));
                cmd.addAll(batch);
                exec(cmd, Duration.ofMinutes(5)).orThrow(I18n.t("ssh.delete", host, batch.getFirst()));
            }
        }
    }

    @Override
    public void deleteRecursive(String path) {
        refuseRoot(path);
        if (windows) {
            String script = WIN_DELETE_TREE + "\n$p = " + lit(path) + "\n"
                    + "if ([IO.Directory]::Exists($p)) { Remove-Tree (New-Object IO.DirectoryInfo $p) }\n"
                    + "elseif ([IO.File]::Exists($p)) { Remove-Tree (New-Object IO.FileInfo $p) }";
            psOrThrow(script, Duration.ofMinutes(10), I18n.t("ssh.delete", host, path));
            return;
        }
        ExecResult r = exec(List.of("rm", "-rf", "--", path), Duration.ofMinutes(10));
        if (!r.ok() && !isEmptyDirectory(path)) {
            r.orThrow(I18n.t("ssh.delete", host, path));
        }
    }

    /** 内容已经删完、只剩目录本身：见 {@link Target#deleteRecursive}。 */
    private boolean isEmptyDirectory(String path) {
        return exec(List.of("sh", "-c", "[ -d \"$1\" ] && [ ! -L \"$1\" ] && c=$(ls -A -- \"$1\") && [ -z \"$c\" ]", "sh", path),
                Duration.ofMinutes(1)).ok();
    }

    @Override
    public void move(String from, String to) {
        mkdirs(TargetPaths.parent(to));
        if (windows) {
            psOrThrow("$f = " + lit(from) + "; $t = " + lit(to) + "\n"
                            + "if ([IO.Directory]::Exists($f)) { [IO.Directory]::Move($f, $t) } else { [IO.File]::Move($f, $t) }",
                    Duration.ofMinutes(5), I18n.t("ssh.move", host, from, to));
            return;
        }
        exec(List.of("mv", from, to), Duration.ofMinutes(5)).orThrow(I18n.t("ssh.move", host, from, to));
    }

    @Override
    public List<String> list(String dir) {
        ExecResult r = windows
                ? ps("$d = " + lit(dir) + "\nif ([IO.Directory]::Exists($d)) { foreach ($e in [IO.Directory]::EnumerateFileSystemEntries($d)) "
                + "{ [Console]::Out.WriteLine([IO.Path]::GetFileName($e)) } }", Duration.ofSeconds(30))
                : exec(List.of("ls", "-A1", dir), Duration.ofSeconds(30));
        if (!r.ok()) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (String line : r.stdout().split("\r?\n")) {
            if (!line.isBlank()) {
                names.add(line.strip());
            }
        }
        names.sort(String::compareTo);
        return names;
    }

    @Override
    public String sha256(String path) {
        if (windows) {
            return ps("(Get-FileHash -Algorithm SHA256 -LiteralPath " + lit(path) + ").Hash", Duration.ofMinutes(10))
                    .orThrow(I18n.t("ssh.read", host, path)).firstLine().toLowerCase(Locale.ROOT);
        }
        String q = Shell.quote(path);
        return execShell("(sha256sum " + q + " 2>/dev/null || shasum -a 256 " + q + ") | awk '{print $1}'",
                Duration.ofMinutes(10)).orThrow(I18n.t("ssh.read", host, path)).firstLine().toLowerCase(Locale.ROOT);
    }

    @Override
    public SystemProbe probe() {
        SystemProbe pr = probe;
        if (pr == null) {
            pr = windows ? new RemoteWindowsProbe(this) : new PosixProbe(this);
            probe = pr;
        }
        return pr;
    }

    @Override
    public void close() {
        session.disconnect();
    }
}
