package org.slackerdb.installer.testing;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.target.ExecResult;
import org.slackerdb.installer.internal.target.LocalTarget;
import org.slackerdb.installer.internal.target.NoPrivilegeException;
import org.slackerdb.installer.internal.target.Platform;
import org.slackerdb.installer.internal.target.Privilege;
import org.slackerdb.installer.internal.target.SystemProbe;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 测试用目标机（F-TST-01）：文件操作和普通命令在本机真实执行（安装目录放在临时目录里），
 * 特权命令只记录不执行（不会真的调用 systemctl），系统探测结果可设定。
 *
 * <p>可以假装成任意平台（默认 linux-x64），这样在开发机上也能测试 Linux 的服务注册与检查逻辑。</p>
 */
public class TempDirTarget extends LocalTarget {

    private final FakeProbe probe = new FakeProbe();
    private final List<String> privileged = Collections.synchronizedList(new ArrayList<>());
    private volatile String osVersion;

    public TempDirTarget(String name, Platform platform, Privilege privilege) {
        super(name, platform, privilege);
    }

    public TempDirTarget(String name) {
        this(name, Platform.LINUX_X64, Privilege.ROOT);
    }

    @Override
    public ExecResult execPrivileged(List<String> command, Duration timeout) {
        if (!privilege().canElevate()) {
            throw new NoPrivilegeException(I18n.t("test.noRoot", name()));
        }
        privileged.add(String.join(" ", command));
        return new ExecResult(0, "", "", false);
    }

    @Override
    public ExecResult execPrivilegedShell(String script, Duration timeout) {
        if (!privilege().canElevate()) {
            throw new NoPrivilegeException(I18n.t("test.noRoot", name()));
        }
        privileged.add(script);
        return new ExecResult(0, "", "", false);
    }

    /** 记录下来的特权命令（按执行顺序）。 */
    public List<String> privilegedCommands() {
        synchronized (privileged) {
            return List.copyOf(privileged);
        }
    }

    @Override
    public SystemProbe probe() {
        return probe;
    }

    /** 设定探测结果。 */
    public FakeProbe fakeProbe() {
        return probe;
    }

    /** 设定操作系统版本（如 {@code 6.3.9600} 模拟 Windows 8.1）；不设时与 {@link LocalTarget} 相同。 */
    public TempDirTarget osVersion(String version) {
        this.osVersion = version;
        return this;
    }

    @Override
    public String osVersion() {
        String v = osVersion;
        return v != null ? v : super.osVersion();
    }

    @Override
    public String user() {
        return "installer";
    }

    @Override
    public void close() {
        // 测试中同一个目标机会被多次连接，不关闭
    }
}
