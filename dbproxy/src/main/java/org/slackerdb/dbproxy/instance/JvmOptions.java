package org.slackerdb.dbproxy.instance;

import org.slackerdb.common.utils.JvmArguments;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 托管实例的 JVM 参数。
 *
 * <p>优先级（高 → 低）：</p>
 * <ol>
 *   <li>实例自己的 {@code jvm.options}（存在即生效，<b>整体替换</b>下面的默认值）；</li>
 *   <li>代理配置项 {@code instance_jvm_options}（统一默认值）；</li>
 *   <li>代理进程自身的 JVM 参数（{@link JvmArguments#inheritable()}）。</li>
 * </ol>
 *
 * <p>不做"逐项合并"：{@code -Xms8g}（继承）+ {@code -Xmx4g}（实例）这种组合会让 JVM
 * 直接因为初始堆大于最大堆而拒绝启动。要保留默认值里的某项，把它一起写进 {@code jvm.options}。</p>
 *
 * <p>{@code jvm.options} 一行是一个完整的 argv（不需要再加引号），所以参数内部可以有空格；
 * 空行与 {@code #} 开头的注释行被忽略。文件<b>存在但为空</b>表示"显式不传任何 JVM 参数"，
 * 与文件<b>不存在</b>（每次启动实时继承）是两种不同的语义。</p>
 */
public final class JvmOptions {

    /** create 时使用的参数名（CLI 的 {@code --javavm_options}、HTTP 的 {@code javavm_options}）。 */
    public static final String OPTION_KEY = "javavm_options";

    /** 实例目录里的文件名。 */
    public static final String FILE_NAME = "jvm.options";

    /** 防御性上限：JVM 参数不会这么多，超了几乎一定是误用。 */
    private static final int MAX_OPTIONS = 64;
    private static final int MAX_TEXT_LENGTH = 8192;

    /**
     * 会改变"启动什么"的启动器参数。
     *
     * <p>正常 JVM 参数都出现在 {@code -jar <dbserver.jar>} 之前，如果允许这些项，
     * 用户就可以用 {@code javavm_options} 把 dbserver jar 顶掉（例如 {@code -jar evil.jar}）。
     * 它们不是运行参数，而是"启动形态"参数，必须走代理自己的配置。</p>
     */
    private static final List<String> FORBIDDEN_EXACT = List.of(
            "-jar", "-cp", "-classpath", "--class-path",
            "-p", "--module-path", "-m", "--module", "--source");

    private JvmOptions() {
    }

    /** JVM 参数的来源（用于日志、管理 API 与排障）。 */
    public enum Source {
        /** 实例自己的 {@code jvm.options}。 */
        INSTANCE("instance"),
        /** 代理配置项 {@code instance_jvm_options}。 */
        PROXY("proxy"),
        /** 代理进程自身的 JVM 参数。 */
        INHERIT("inherit");

        private final String wireName;

        Source(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }
    }

    /** 解析结果：最终要拼进 java 命令行的参数 + 它们从哪来。 */
    public record Resolved(List<String> options, Source source) {
        public Resolved {
            options = List.copyOf(options);
        }
    }

    /**
     * 计算一个实例本次启动要用的 JVM 参数。
     *
     * @param optionsFile 实例的 {@code jvm.options}（可以不存在）
     * @param proxyDefault 代理配置项 {@code instance_jvm_options}；空/空白表示未配置
     */
    public static Resolved resolve(Path optionsFile, String proxyDefault) {
        List<String> instanceOptions = loadIfPresent(optionsFile);
        if (instanceOptions != null) {
            return new Resolved(instanceOptions, Source.INSTANCE);
        }
        if (proxyDefault != null && !proxyDefault.isBlank()) {
            return new Resolved(parse(proxyDefault), Source.PROXY);
        }
        return new Resolved(JvmArguments.inheritable(), Source.INHERIT);
    }

    /**
     * 解析 create 传入的一行参数串。
     *
     * <p>空格与逗号都是分隔符（CLI 管理通道不能带空格，用逗号；HTTP 接口一般用空格），
     * 支持引号与反斜杠转义，规则见 {@link JvmArguments#tokenize(String)}。</p>
     *
     * @param text 参数串；null/空白表示"显式不传任何 JVM 参数"
     * @return 只读参数列表（可能为空）
     * @throws InstanceException 取值不合法（400）
     */
    public static List<String> parse(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        if (text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0) {
            throw new InstanceException(InstanceException.BAD_REQUEST,
                    OPTION_KEY + " must be a single line.");
        }
        if (text.length() > MAX_TEXT_LENGTH) {
            throw new InstanceException(InstanceException.BAD_REQUEST,
                    OPTION_KEY + " is too long (limit " + MAX_TEXT_LENGTH + " characters).");
        }

        List<String> tokens;
        try {
            tokens = JvmArguments.tokenize(text);
        } catch (IllegalArgumentException invalid) {
            throw new InstanceException(InstanceException.BAD_REQUEST,
                    "Invalid " + OPTION_KEY + ": " + invalid.getMessage() + ".");
        }

        List<String> options = new ArrayList<>(tokens.size());
        for (String token : tokens) {
            validate(token, OPTION_KEY);
            options.add(token);
        }
        if (options.size() > MAX_OPTIONS) {
            throw new InstanceException(InstanceException.BAD_REQUEST,
                    OPTION_KEY + " has too many arguments (limit " + MAX_OPTIONS + ").");
        }
        return List.copyOf(options);
    }

    /**
     * 生成 {@code jvm.options} 的正文：一行一个参数。
     *
     * <p>参数里不允许换行（{@link #parse(String)} 已经拦住），所以不需要再做转义。</p>
     */
    public static String render(List<String> options) {
        if (options == null || options.isEmpty()) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (String option : options) {
            validate(option, OPTION_KEY);
            text.append(option).append('\n');
        }
        return text.toString();
    }

    /**
     * 读取实例的 {@code jvm.options}。
     *
     * @return 文件不存在返回 {@code null}（= 继续继承）；存在但无有效行返回空列表（= 显式不传）
     * @throws InstanceException 读不了文件，或文件里有一行不是合法 JVM 参数（400/500）
     */
    public static List<String> loadIfPresent(Path file) {
        if (file == null || !Files.exists(file)) {
            return null;
        }
        if (!Files.isRegularFile(file)) {
            throw new InstanceException(InstanceException.INTERNAL,
                    file + " exists but is not a regular file.");
        }

        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException ioe) {
            throw new InstanceException(InstanceException.INTERNAL,
                    "Cannot read " + file + ": " + ioe.getMessage(), ioe);
        }

        List<String> options = new ArrayList<>();
        for (int index = 0; index < lines.size(); index++) {
            String line = lines.get(index);
            if (line.isBlank() || line.stripLeading().startsWith("#")) {
                continue;
            }
            // 刻意不 trim：一行就是一个完整参数，前后空白也可能是它的一部分。
            validate(line, file + ":" + (index + 1));
            options.add(line);
        }
        if (options.size() > MAX_OPTIONS) {
            throw new InstanceException(InstanceException.BAD_REQUEST,
                    file + " has too many arguments (limit " + MAX_OPTIONS + ").");
        }
        return List.copyOf(options);
    }

    private static void validate(String option, String where) {
        if (option == null || option.isEmpty()) {
            throw new InstanceException(InstanceException.BAD_REQUEST,
                    "Empty JVM option in " + where + ".");
        }
        if (option.startsWith("@")) {
            throw new InstanceException(InstanceException.BAD_REQUEST,
                    "JVM option [" + option + "] in " + where
                            + " is not allowed: @argfiles are not supported.");
        }
        if (!option.startsWith("-")) {
            throw new InstanceException(InstanceException.BAD_REQUEST,
                    "JVM option [" + option + "] in " + where
                            + " is not allowed: every option must start with '-'.");
        }
        // 文件格式是"一行一个 argv"，所以这里还要防住 "-jar evil.jar" 这种把
        // "被禁用的启动器参数 + 取值"写在同一行里的绕过方式。
        String head = firstWord(option);
        if (FORBIDDEN_EXACT.contains(head)
                || head.startsWith("--class-path=")
                || head.startsWith("--module-path=")
                || head.startsWith("--module=")
                || head.startsWith("--source=")) {
            throw new InstanceException(InstanceException.BAD_REQUEST,
                    "JVM option [" + option + "] in " + where
                            + " is not allowed: it would change which program is launched.");
        }
    }

    /** 取第一个空白前的部分（用于识别"选项 + 取值"被写在同一行的情况）。 */
    private static String firstWord(String option) {
        for (int index = 0; index < option.length(); index++) {
            char ch = option.charAt(index);
            if (ch == ' ' || ch == '\t') {
                return option.substring(0, index);
            }
        }
        return option;
    }
}
