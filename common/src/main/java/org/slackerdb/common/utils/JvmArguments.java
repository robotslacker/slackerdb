package org.slackerdb.common.utils;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * JVM 参数的继承与分词。
 *
 * <p>后台副本（{@code --daemon}）、代理拉起的数据库实例都需要回答同一个问题：
 * "当前 JVM 的命令行上有哪些参数可以原样传给下一个 JVM？" 这里集中这一份策略，
 * 避免 {@link AppDaemon} 与 dbproxy 的实例启动器各写一套、逐渐跑偏。</p>
 *
 * <h3>继承什么</h3>
 * <p>基于 {@link ManagementFactory#getRuntimeMXBean()} 的 {@code getInputArguments()}：
 * 它只包含 JVM 参数（{@code -Xmx}/{@code -XX}/{@code -D}/{@code --add-opens=...}），
 * <b>不包含</b> {@code -jar}/{@code -cp}/主类/应用参数，因此可以放心拼到子进程的 java 命令前面。
 * 注意 JVM 会把 {@code --add-opens value} 这种"选项 + 独立取值"归一化成
 * {@code --add-opens=value} 放进这个列表，所以列表里的元素都是独立的 argv。</p>
 *
 * <h3>不继承什么</h3>
 * <ul>
 *   <li>JDWP 调试参数：子进程复用同一个调试端口会绑定失败并直接退出；</li>
 *   <li>{@code JAVA_TOOL_OPTIONS} / {@code JDK_JAVA_OPTIONS} / {@code _JAVA_OPTIONS}
 *       里已经出现的参数：这些环境变量会被子进程<b>自动</b>再应用一次，
 *       再显式拼一遍会让 {@code -javaagent} 之类的参数执行两次。</li>
 * </ul>
 */
public final class JvmArguments {

    /** 会被 JVM/启动器自动应用的参数环境变量；子进程继承了环境，就不该再显式传一遍。 */
    private static final List<String> ARGUMENT_ENV_VARS =
            List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS");

    private JvmArguments() {
    }

    /**
     * 当前 JVM 上可以传给子 JVM 的参数（保持原始顺序）。
     *
     * @return 只读列表；没有可继承参数时为空列表
     */
    public static List<String> inheritable() {
        return inheritable(ManagementFactory.getRuntimeMXBean().getInputArguments(), System.getenv());
    }

    /**
     * {@link #inheritable()} 的可测试版本：显式给出原始参数与环境变量。
     *
     * @param rawArguments 当前 JVM 的 {@code getInputArguments()} 结果；可为 null
     * @param environment  环境变量；可为 null（此时不做"环境变量重复项"过滤）
     */
    static List<String> inheritable(List<String> rawArguments, Map<String, String> environment) {
        List<String> inherited = new ArrayList<>();
        if (rawArguments != null) {
            for (String argument : rawArguments) {
                if (argument == null || argument.isBlank() || isDebugAgent(argument)) {
                    continue;
                }
                inherited.add(argument);
            }
        }

        if (environment != null) {
            for (String name : ARGUMENT_ENV_VARS) {
                String value = environment.get(name);
                if (value == null || value.isBlank()) {
                    continue;
                }
                List<String> environmentArguments;
                try {
                    environmentArguments = tokenize(value, false);
                } catch (IllegalArgumentException invalidEnvironmentValue) {
                    // 环境变量本身写坏了：不动继承列表，让 JVM 自己把错误报出来
                    continue;
                }
                for (String environmentArgument : environmentArguments) {
                    // 只删一个：同一个参数可能在命令行上也被显式给过，留下那一份
                    inherited.remove(environmentArgument);
                }
            }
        }
        return List.copyOf(inherited);
    }

    /** 是否是 JDWP 调试参数（大小写不敏感：{@code -Xrunjdwp} 的历史写法也覆盖）。 */
    static boolean isDebugAgent(String argument) {
        String lower = argument.toLowerCase(Locale.ROOT);
        return lower.startsWith("-agentlib:jdwp") || lower.startsWith("-xrunjdwp");
    }

    /**
     * 把一行参数串拆成 argv。
     *
     * <p>空格和逗号都作为分隔符（CLI 管理通道不能带空格，所以用逗号；HTTP 接口通常用空格），
     * 支持单引号、双引号与反斜杠转义。规则尽量贴近 shell，但只保留"用得到"的部分：</p>
     * <ul>
     *   <li>单引号内全部按字面量处理；双引号内 {@code \"} / {@code \\} 是转义，其余反斜杠保留
     *       （Windows 路径 {@code C:\Program Files\x} 不会被吃掉）；</li>
     *   <li>引号外反斜杠只转义空白、逗号、引号、反斜杠，其它情况保留反斜杠
     *       （{@code -Dfoo=C:\data} 不会被误改）。</li>
     * </ul>
     *
     * @throws IllegalArgumentException 引号没有闭合
     */
    public static List<String> tokenize(String text) {
        return tokenize(text, true);
    }

    /**
     * {@link #tokenize(String)} 的内部形态。
     *
     * @param commaSeparator 是否把逗号也当分隔符（环境变量按 JVM 自己的规则只按空白分，传 false）
     */
    static List<String> tokenize(String text, boolean commaSeparator) {
        List<String> tokens = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return tokens;
        }

        StringBuilder current = new StringBuilder();
        boolean hasToken = false;
        int index = 0;
        while (index < text.length()) {
            char ch = text.charAt(index);

            if (ch == '\'') {
                hasToken = true;
                index++;
                while (index < text.length() && text.charAt(index) != '\'') {
                    current.append(text.charAt(index++));
                }
                if (index >= text.length()) {
                    throw new IllegalArgumentException("unterminated single quote");
                }
                index++;   // 跳过收尾的单引号
            } else if (ch == '"') {
                hasToken = true;
                index++;
                while (index < text.length() && text.charAt(index) != '"') {
                    char inner = text.charAt(index);
                    if (inner == '\\' && index + 1 < text.length()
                            && (text.charAt(index + 1) == '"' || text.charAt(index + 1) == '\\')) {
                        current.append(text.charAt(index + 1));
                        index += 2;
                    } else {
                        current.append(inner);
                        index++;
                    }
                }
                if (index >= text.length()) {
                    throw new IllegalArgumentException("unterminated double quote");
                }
                index++;   // 跳过收尾的双引号
            } else if (ch == '\\') {
                hasToken = true;
                if (index + 1 >= text.length()) {
                    current.append('\\');
                    index++;
                } else {
                    char next = text.charAt(index + 1);
                    if (next == '\\' || next == '\'' || next == '"' || next == ' '
                            || next == '\t' || (commaSeparator && next == ',')) {
                        current.append(next);
                    } else {
                        // 不是"会被吃掉的"转义：保留反斜杠，避免破坏 Windows 路径
                        current.append('\\').append(next);
                    }
                    index += 2;
                }
            } else if (isSeparator(ch, commaSeparator)) {
                if (hasToken) {
                    tokens.add(current.toString());
                    current.setLength(0);
                    hasToken = false;
                }
                index++;
            } else {
                current.append(ch);
                hasToken = true;
                index++;
            }
        }
        if (hasToken) {
            tokens.add(current.toString());
        }
        return List.copyOf(tokens);
    }

    private static boolean isSeparator(char ch, boolean commaSeparator) {
        return ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r'
                || (commaSeparator && ch == ',');
    }
}
