package org.slackerdb.installer.internal.target;

import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 命令行拼接与转义。 */
public final class Shell {

    private static final Pattern POSIX_SAFE = Pattern.compile("[A-Za-z0-9_@%+=:,./-]+");
    private static final Pattern CMD_SAFE = Pattern.compile("[A-Za-z0-9_@+=:,./\\\\-]+");

    private Shell() {
    }

    /** POSIX shell 单引号转义。 */
    public static String quote(String arg) {
        if (arg.isEmpty()) {
            return "''";
        }
        if (POSIX_SAFE.matcher(arg).matches()) {
            return arg;
        }
        return "'" + arg.replace("'", "'\"'\"'") + "'";
    }

    public static String join(List<String> cmd) {
        return cmd.stream().map(Shell::quote).collect(Collectors.joining(" "));
    }

    /** Windows cmd.exe 的参数转义（用于生成 .bat 脚本）。 */
    public static String quoteCmd(String arg) {
        if (!arg.isEmpty() && CMD_SAFE.matcher(arg).matches()) {
            return arg;
        }
        // .bat 里 % 会触发变量展开，写成 %% 才是字面量；引号按 MSVCRT 规则用 \" 转义。
        return "\"" + arg.replace("%", "%%").replace("\"", "\\\"") + "\"";
    }

    public static String joinCmd(List<String> cmd) {
        return cmd.stream().map(Shell::quoteCmd).collect(Collectors.joining(" "));
    }
}
