package org.slackerdb.installer.internal.target;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

/**
 * 远程 Windows 节点（OpenSSH Server）上的命令行构造。
 *
 * <p>每条命令都包成 {@code powershell.exe -EncodedCommand <base64>}：base64 只含 {@code [A-Za-z0-9+/=]}，
 * 不论 sshd 的默认 shell 是 cmd 还是 PowerShell，都不用再处理转义。Windows 10 自带 PowerShell 5.1，
 * 脚本只用 5.1 的语法和 .NET Framework API。</p>
 *
 * <p>外部程序用 {@code System.Diagnostics.Process} 启动：参数行由这里按 Windows 参数规则
 * （{@code CommandLineToArgvW}）拼好，不经过 PowerShell 自己的参数传递（5.1 会弄丢参数里的双引号）。</p>
 */
public final class PowerShell {

    /** sshd 用 {@code cmd.exe /c} 执行命令，cmd 的命令行上限是 8191 个字符；超过这个长度的脚本改为先上传再执行。 */
    static final int MAX_INLINE_COMMAND = 7600;

    /** 超时退出时写到 stderr 的标记。 */
    static final String TIMEOUT_MARKER = "__INSTALLER_EXEC_TIMEOUT__";

    private static final String PRELUDE = String.join("\n",
            "$ProgressPreference = 'SilentlyContinue'",
            "$ErrorActionPreference = 'Stop'",
            "try { [Console]::OutputEncoding = New-Object System.Text.UTF8Encoding $false } catch { }",
            "");

    private PowerShell() {
    }

    /** PowerShell 单引号字符串字面量。 */
    public static String literal(String s) {
        return "'" + s.replace("'", "''") + "'";
    }

    /** 字符串数组字面量：{@code @('a','b')}。 */
    public static String array(List<String> items) {
        StringBuilder sb = new StringBuilder("@(");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(literal(items.get(i)));
        }
        return sb.append(')').toString();
    }

    /** 包上统一的前导和异常处理：未捕获的异常写到 stderr，退出码 1（而不是 PowerShell 的 CLIXML 错误流）。 */
    public static String wrap(String body) {
        return PRELUDE
                + "try {\n" + body + "\n} catch {\n"
                + "  [Console]::Error.WriteLine($_.Exception.Message)\n"
                + "  exit 1\n"
                + "}\n";
    }

    /** {@code powershell.exe -EncodedCommand ...} 命令行。 */
    public static String encodedCommand(String script) {
        String b64 = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        return "powershell.exe -NoLogo -NoProfile -NonInteractive -ExecutionPolicy Bypass -EncodedCommand " + b64;
    }

    /** 执行脚本文件的命令行（脚本太长、放不进一条命令行时用）。 */
    public static String fileCommand(String scriptPath) {
        return "powershell.exe -NoLogo -NoProfile -NonInteractive -ExecutionPolicy Bypass -File \""
                + scriptPath.replace('/', '\\') + "\"";
    }

    /**
     * 启动一个外部程序、收集输出、等待退出的脚本。
     *
     * @param file      程序（{@code tar}、{@code sc.exe}、{@code C:/x/bin/a.bat} ……；按 PATH 查找）
     * @param arguments 已按 Windows 规则拼好的参数行
     * @param timeoutMs 超时毫秒数：超时后结束整个进程树，stderr 写 {@link #TIMEOUT_MARKER}
     */
    public static String startProcess(String file, String arguments, long timeoutMs) {
        return String.join("\n",
                "$psi = New-Object System.Diagnostics.ProcessStartInfo",
                "$psi.FileName = " + literal(file),
                "$psi.Arguments = " + literal(arguments),
                "$psi.UseShellExecute = $false",
                "$psi.CreateNoWindow = $true",
                "$psi.RedirectStandardInput = $true",
                "$psi.RedirectStandardOutput = $true",
                "$psi.RedirectStandardError = $true",
                "try { $p = [System.Diagnostics.Process]::Start($psi) } catch {",
                "  [Console]::Error.WriteLine($_.Exception.Message); exit 127",
                "}",
                "$p.StandardInput.Close()",
                "$o = $p.StandardOutput.ReadToEndAsync()",
                "$e = $p.StandardError.ReadToEndAsync()",
                "if (-not $p.WaitForExit(" + Math.max(1, timeoutMs) + ")) {",
                // 5.1 在 $ErrorActionPreference=Stop 下会把外部程序的 stderr 当成异常，这里不关心 taskkill 的输出
                "  try { & taskkill.exe /T /F /PID $p.Id 2>&1 | Out-Null } catch { }",
                "  [Console]::Out.Write($o.Result); [Console]::Error.Write($e.Result)",
                "  [Console]::Error.WriteLine('" + TIMEOUT_MARKER + "')",
                "  exit 258",
                "}",
                "$p.WaitForExit()",
                "[Console]::Out.Write($o.Result)",
                "[Console]::Error.Write($e.Result)",
                "exit $p.ExitCode");
    }

    /** 按 {@code CommandLineToArgvW} 规则转义一个参数。 */
    public static String quoteArg(String arg) {
        if (!arg.isEmpty() && arg.chars().noneMatch(c -> c == ' ' || c == '\t' || c == '"' || c == '\n' || c == '\u000b')) {
            return arg;
        }
        StringBuilder sb = new StringBuilder("\"");
        int backslashes = 0;
        for (int i = 0; i < arg.length(); i++) {
            char c = arg.charAt(i);
            if (c == '\\') {
                backslashes++;
                continue;
            }
            if (c == '"') {
                sb.append("\\".repeat(backslashes * 2 + 1));
            } else {
                sb.append("\\".repeat(backslashes));
            }
            backslashes = 0;
            sb.append(c);
        }
        sb.append("\\".repeat(backslashes * 2));
        return sb.append('"').toString();
    }

    /** 参数列表 → 参数行（不含程序名）。 */
    public static String joinArgs(List<String> args) {
        StringBuilder sb = new StringBuilder();
        for (String a : args) {
            if (!sb.isEmpty()) {
                sb.append(' ');
            }
            sb.append(quoteArg(a));
        }
        return sb.toString();
    }

    /**
     * 去掉 PowerShell 写进 stderr 的 CLIXML（{@code #< CLIXML} 开头的序列化错误/进度记录），
     * 只保留其中的错误文本。
     */
    public static String cleanStderr(String err) {
        if (err == null || !err.contains("#< CLIXML")) {
            return err;
        }
        StringBuilder out = new StringBuilder();
        for (String line : err.split("\r?\n")) {
            if (line.startsWith("#< CLIXML")) {
                continue;
            }
            if (line.startsWith("<Objs")) {
                var m = java.util.regex.Pattern.compile("<S S=\"Error\">(.*?)</S>").matcher(line);
                while (m.find()) {
                    out.append(m.group(1).replace("_x000D__x000A_", "\n").replace("&lt;", "<")
                            .replace("&gt;", ">").replace("&amp;", "&"));
                }
                continue;
            }
            out.append(line).append('\n');
        }
        return out.toString();
    }

    /** {@code C:/x/y}、{@code C:\x\y} → OpenSSH SFTP 使用的 {@code /C:/x/y}。 */
    public static String sftpPath(String windowsPath) {
        String p = windowsPath.replace('\\', '/');
        if (p.length() >= 2 && p.charAt(1) == ':') {
            return "/" + p;
        }
        return p;
    }
}
