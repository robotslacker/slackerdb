package org.slackerdb.installer.internal.target;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/** 远程 Windows 节点的探测：通过 SSH 执行 PowerShell 5.1（.NET Framework API），语义与本机的 {@link WindowsProbe} 一致。 */
public class RemoteWindowsProbe implements SystemProbe {

    private static final Duration T = Duration.ofSeconds(30);

    private final SshTarget target;

    public RemoteWindowsProbe(SshTarget target) {
        this.target = target;
    }

    private String first(String script) {
        ExecResult r = target.ps(script, T);
        return r.ok() ? r.firstLine() : "";
    }

    private static long parse(String v) {
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    @Override
    public long freeSpaceBytes(String path) {
        return parse(first(String.join("\n",
                "$p = " + PowerShell.literal(path.replace('/', '\\')),
                "while ($p -and -not (Test-Path -LiteralPath $p)) { $p = Split-Path -Parent $p }",
                "if (-not $p) { exit 1 }",
                "(New-Object IO.DriveInfo ([IO.Path]::GetPathRoot((Resolve-Path -LiteralPath $p).ProviderPath))).AvailableFreeSpace")));
    }

    @Override
    public long totalMemoryBytes() {
        return parse(first("(Get-CimInstance -ClassName Win32_ComputerSystem).TotalPhysicalMemory"));
    }

    @Override
    public boolean isPortListening(int port) {
        // 与本机 WindowsProbe 相同：独占绑定 0.0.0.0:port，绑不上就算被占用
        return target.ps(String.join("\n",
                "$l = New-Object Net.Sockets.TcpListener([Net.IPAddress]::Any, " + port + ")",
                "$l.ExclusiveAddressUse = $true",
                "try { $l.Start(); $l.Stop(); exit 1 } catch { exit 0 }"), T).exitCode() == 0;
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
        return parse(first("[DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()"));
    }

    @Override
    public boolean commandExists(String command) {
        return target.exec(List.of("where.exe", command), Duration.ofSeconds(20)).ok();
    }

    @Override
    public boolean canConnect(String host, int port, int timeoutSeconds) {
        return target.ps(String.join("\n",
                "$c = New-Object Net.Sockets.TcpClient",
                "try {",
                "  $a = $c.BeginConnect(" + PowerShell.literal(host) + ", " + port + ", $null, $null)",
                "  if ($a.AsyncWaitHandle.WaitOne(" + timeoutSeconds * 1000L + ") -and $c.Connected) { exit 0 } else { exit 1 }",
                "} catch { exit 1 } finally { $c.Close() }"), Duration.ofSeconds(timeoutSeconds + 30L)).ok();
    }
}
