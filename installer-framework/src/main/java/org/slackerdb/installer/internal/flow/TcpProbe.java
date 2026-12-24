package org.slackerdb.installer.internal.flow;

import org.slackerdb.installer.Host;
import org.slackerdb.installer.internal.i18n.I18n;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

/** {@link Host#connectError}：本机直接连接，其他节点用系统自带的工具（bash 或 PowerShell）。 */
final class TcpProbe {

    private static final int CONNECT_SECONDS = 5;

    private TcpProbe() {
    }

    /** 从节点上连接 host:port；成功时返回 null，否则返回原因。 */
    static String connect(Host node, String host, int port) {
        if (node.isLocal()) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(host, port), CONNECT_SECONDS * 1000);
                return null;
            } catch (IOException | IllegalArgumentException e) {
                return e.getMessage() == null ? e.toString() : e.getMessage();
            }
        }
        if (!host.matches("[A-Za-z0-9._:%\\[\\]-]+")) {
            return I18n.t("check.connect.badHost", host);
        }
        Host.ExecOutput out;
        if (node.isWindows()) {
            out = node.exec("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
                    "$c = New-Object Net.Sockets.TcpClient; if (-not $c.ConnectAsync('" + host + "', " + port + ").Wait("
                            + CONNECT_SECONDS * 1000 + ")) { exit 1 }");
        } else if (node.commandExists("bash")) {
            // timeout 属于 coreutils；没有时靠系统自己的连接超时
            String prefix = node.commandExists("timeout") ? "timeout " + CONNECT_SECONDS + " " : "";
            out = node.exec("sh", "-c", prefix + "bash -c 'exec 3<>\"/dev/tcp/$0/$1\"' \"$0\" \"$1\"", host, Integer.toString(port));
        } else {
            return null;   // 没有可用的工具：不误报，安装时的探针会真正连接
        }
        if (out.ok()) {
            return null;
        }
        String text = out.stderr().isBlank() ? out.stdout() : out.stderr();
        String last = text.strip().lines().reduce((a, b) -> b).orElse("");
        return last.isEmpty() ? I18n.t("check.connect.timeout") : last;
    }
}
