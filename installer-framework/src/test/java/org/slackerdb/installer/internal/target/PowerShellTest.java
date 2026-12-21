package org.slackerdb.installer.internal.target;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 远程 Windows 命令行构造（真机验证见 installer-framework/docs/WINDOWS-CLUSTER-TEST.md）。 */
class PowerShellTest {

    @Test
    void windowsArgumentQuotingFollowsCommandLineToArgvW() {
        assertEquals("tar", PowerShell.quoteArg("tar"));
        assertEquals("C:\\x\\y", PowerShell.quoteArg("C:\\x\\y"));
        assertEquals("\"\"", PowerShell.quoteArg(""));
        assertEquals("\"C:\\Program Files\\x\"", PowerShell.quoteArg("C:\\Program Files\\x"));
        // 结尾的反斜杠在加引号时要加倍，否则会转义掉结尾引号
        assertEquals("\"C:\\a b\\\\\"", PowerShell.quoteArg("C:\\a b\\"));
        // 引号前的反斜杠加倍再加一个
        assertEquals("\"say \\\"hi\\\"\"", PowerShell.quoteArg("say \"hi\""));
        assertEquals("\"a\\\\\\\"b\"", PowerShell.quoteArg("a\\\"b"));
        assertEquals("-xzf \"C:/a b/p.tar.gz\" -C C:/x", PowerShell.joinArgs(List.of("-xzf", "C:/a b/p.tar.gz", "-C", "C:/x")));
    }

    @Test
    void literalsEscapeSingleQuotes() {
        assertEquals("'it''s'", PowerShell.literal("it's"));
        assertEquals("@('a','b''c')", PowerShell.array(List.of("a", "b'c")));
    }

    @Test
    void encodedCommandIsShellSafeAndRoundTrips() {
        String script = PowerShell.wrap("Write-Output 'a & b | \"c\" %PATH% 中文'");
        String cmd = PowerShell.encodedCommand(script);
        String b64 = cmd.substring(cmd.lastIndexOf(' ') + 1);
        assertTrue(b64.matches("[A-Za-z0-9+/=]+"), b64);
        assertEquals(script, new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_16LE));
        assertTrue(cmd.startsWith("powershell.exe -NoLogo -NoProfile -NonInteractive"));
    }

    @Test
    void startProcessScriptCarriesFileArgumentsAndTimeout() {
        String s = PowerShell.startProcess("C:/My App/run.bat", "--port 7000", 5000);
        assertTrue(s.contains("$psi.FileName = 'C:/My App/run.bat'"), s);
        assertTrue(s.contains("$psi.Arguments = '--port 7000'"), s);
        assertTrue(s.contains("WaitForExit(5000)"), s);
        assertTrue(s.contains(PowerShell.TIMEOUT_MARKER), s);
    }

    @Test
    void sftpPathsUseLeadingSlashDrive() {
        assertEquals("/C:/x/y.tar.gz", PowerShell.sftpPath("C:\\x\\y.tar.gz"));
        assertEquals("/D:/data", PowerShell.sftpPath("D:/data"));
        assertEquals("/opt/x", PowerShell.sftpPath("/opt/x"));
    }

    @Test
    void clixmlIsReducedToErrorText() {
        String err = "#< CLIXML\n<Objs Version=\"1.1.0.1\" xmlns=\"x\"><S S=\"Error\">Access denied_x000D__x000A_</S></Objs>";
        String cleaned = PowerShell.cleanStderr(err);
        assertTrue(cleaned.contains("Access denied"), cleaned);
        assertFalse(cleaned.contains("CLIXML"), cleaned);
        assertEquals("plain", PowerShell.cleanStderr("plain"));
    }

    @Test
    void windowsVersionGate() {
        assertTrue(Platforms.isSupportedWindows("10.0.19045"));
        assertTrue(Platforms.isSupportedWindows("10.0"));
        assertTrue(Platforms.isSupportedWindows(""));
        assertFalse(Platforms.isSupportedWindows("6.3.9600"));
        assertFalse(Platforms.isSupportedWindows("6.1"));
    }
}
