package org.slackerdb.dbcli.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 变量替换层：{@code {{name}}} 与 {@code ${name}} 的解析与替换。
 *
 * <h2>来源与优先级（先命中先用；本阶段的取舍见类注释末尾）</h2>
 * <ol>
 *   <li>脚本内变量：{@code _SET @名称 值}（引擎扩展，见下）；</li>
 *   <li>{@code --var NAME=VALUE}（可重复）；</li>
 *   <li>{@code {{ARGV1}}}/{@code {{ARGV2}}}…：{@code _START} 传给子脚本的参数（1 基；越界视为未知名字）；</li>
 *   <li><b>map 规则</b>（{@code --commandmap} 文件 / {@code _LOAD MAP} 的 {@code #.<正则>:} … {@code #.} 段格式），
 *       反复替换至稳定；</li>
 *   <li>环境变量（{@code System.getenv}；另有显式写法 {@code ${ENV(NAME)}}）。</li>
 * </ol>
 *
 * <h2>三条行为约定</h2>
 * <ul>
 *   <li><b>未知名字保持原样</b>（不替换成空串）：脚本里写的 {@code {{没定义}}} 一眼能看见，
 *       而不是"悄悄变成空"；</li>
 *   <li><b>非法写法报可读错误</b>：{@code {{a+b}}}、{@code {{f(x)}}}、{@code {{}}} 这类不是
 *       "普通变量名"的替换目标一律抛 {@link VariableExpressionException}（决策 3：不引入表达式引擎，
 *       也不静默算别的结果）；</li>
 *   <li>替换是**单遍**的：替换结果不再被本层重新扫描（否则值里出现 {@code {{x}}} 会自我递归）。</li>
 * </ul>
 *
 * <h2>map 文件格式</h2>
 * <pre>
 *   #.&lt;正则&gt;:
 *   &lt;替换文本（可多行，按 \n 拼接）&gt;
 *   #.
 * </pre>
 * 命中判定对"整个占位符"（如 {@code {{db}}}）与"裸名字"（{@code db}）各试一次，两种惯例都可用；
 * 只要有一次把文本改掉了就算命中。替换按规则声明顺序**反复应用至稳定**（上限 {@value #MAX_MAP_PASSES} 遍，
 * 防止规则互相放大导致死循环）。
 *
 * <h2>与设计文档 §3.4.1 的一处差异（需要拍板）</h2>
 * <p>§3.4.1 列的来源顺序是"map 规则 → 环境变量 → {@code --var} → {@code ARGVn}"，而本阶段按
 * 任务书实现为"{@code --var}/{@code ARGVn} 优先于 map 与环境变量"（即命令行显式给定的值最硬）。
 * 两种顺序在"同一个名字既给了 {@code --var} 又能被 map 规则命中"时才有差别；本实现选了
 * "命令行 > ARGV > map > 环境变量"，并对脚本内变量（{@code _SET @x v}）额外加成最高优先级。</p>
 */
public final class VariableResolver {

    /** 一条 map 规则。 */
    private record MapRule(Pattern pattern, String replacement) {
    }

    /** {@code {{name}}}（名字两侧允许空白）。 */
    private static final Pattern BRACED = Pattern.compile("\\{\\{\\s*([^{}]*?)\\s*}}");

    /** {@code ${name}}（名字两侧允许空白）。 */
    private static final Pattern DOLLAR = Pattern.compile("\\$\\{\\s*([^{}]*?)\\s*}");

    /** 显式环境变量写法 {@code ${ENV(NAME)}}。 */
    private static final Pattern ENV_FORM = Pattern.compile("\\$\\{\\s*ENV\\(([^)]*)\\)\\s*}");

    /** "普通变量名"：字母/下划线开头，后接字母数字下划线或点（{@code ARGV1} 也符合）。 */
    private static final Pattern PLAIN_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_.]*");

    /** {@code ARGVn}（大小写无关）。 */
    private static final Pattern ARGV_NAME = Pattern.compile("(?i)ARGV(\\d+)");

    /** map 规则的"反复替换至稳定"上限。 */
    private static final int MAX_MAP_PASSES = 32;

    private final Map<String, String> commandLineVariables;

    private final Map<String, String> scriptVariables = new LinkedHashMap<>();

    private final List<MapRule> mapRules = new ArrayList<>();

    private List<String> argv = List.of();

    /**
     * @param commandLineVariables {@code --var NAME=VALUE}（可为 null，等价于空表）
     */
    public VariableResolver(Map<String, String> commandLineVariables) {
        this.commandLineVariables = commandLineVariables == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(commandLineVariables);
    }

    /** {@code _SET @名称 值}：登记一个脚本内变量（优先级最高）。 */
    public void setVariable(String name, String value) {
        scriptVariables.put(name, value);
    }

    /** {@code _START} 进入子脚本时设置子脚本的 {@code ARGVn}。 */
    public void setArgv(List<String> argv) {
        this.argv = argv == null ? List.of() : List.copyOf(argv);
    }

    public List<String> argv() {
        return argv;
    }

    /**
     * 供 {@code _ASSERT} 的 {@code VAR.<名>} 取值用：脚本内变量 + {@code --var} + {@code ARGVn}。
     *
     * <p>不含 map 规则与环境变量：那两者由本类在替换期解析，
     * 断言要取"名字"时用 {@code ENV.<名>} 显式取环境变量。</p>
     */
    public Map<String, String> snapshot() {
        Map<String, String> snapshot = new LinkedHashMap<>(scriptVariables);
        snapshot.putAll(commandLineVariables);
        for (int index = 0; index < argv.size(); index++) {
            snapshot.put("ARGV" + (index + 1), argv.get(index));
        }
        return snapshot;
    }

    /**
     * 载入 map 规则文件（{@code --commandmap} / {@code _LOAD MAP}）。
     *
     * @throws VariableExpressionException 文件不存在、读不了、或正则非法
     */
    public void addCommandMapFile(Path file) {
        if (file == null) {
            throw new VariableExpressionException("Missing map file for _LOAD MAP.");
        }
        if (!Files.isRegularFile(file)) {
            throw new VariableExpressionException("Map file [" + file + "] does not exist.");
        }
        List<String> lines;
        try {
            lines = Utf8Text.readLines(file);
        } catch (IOException readFailed) {
            throw new VariableExpressionException("Cannot read map file [" + file + "]: "
                    + readFailed.getMessage(), readFailed);
        }
        parseMapRules(lines, file);
    }

    private void parseMapRules(List<String> lines, Path source) {
        int index = 0;
        while (index < lines.size()) {
            String line = lines.get(index).strip();
            if (!line.startsWith("#.") || !line.endsWith(":") || line.length() <= 3) {
                index++;
                continue;
            }
            String patternText = line.substring(2, line.length() - 1).strip();
            index++;
            StringBuilder replacement = new StringBuilder();
            while (index < lines.size()) {
                String body = lines.get(index);
                String stripped = body.strip();
                if (stripped.equals("#.") || (stripped.startsWith("#.") && stripped.endsWith(":") && stripped.length() > 3)) {
                    break;
                }
                if (replacement.length() > 0) {
                    replacement.append('\n');
                }
                replacement.append(body);
                index++;
            }
            if (index < lines.size() && lines.get(index).strip().equals("#.")) {
                index++;
            }
            try {
                mapRules.add(new MapRule(Pattern.compile(patternText, Pattern.DOTALL), replacement.toString()));
            } catch (PatternSyntaxException invalidPattern) {
                throw new VariableExpressionException("Invalid map pattern [" + patternText + "] in ["
                        + source + "]: " + invalidPattern.getDescription(), invalidPattern);
            }
        }
    }

    /**
     * 替换一段文本里的全部 {@code {{name}}}/{@code ${name}}/{@code ${ENV(NAME)}}。
     *
     * @throws VariableExpressionException 替换目标不是普通变量名
     */
    public String resolve(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String resolved = replaceEnvForm(text);
        resolved = replacePlaceholders(BRACED, resolved);
        resolved = replacePlaceholders(DOLLAR, resolved);
        return resolved;
    }

    /** {@code ${ENV(NAME)}}：显式取环境变量；取不到时保持原样（与未知名字的处理一致）。 */
    private String replaceEnvForm(String text) {
        Matcher matcher = ENV_FORM.matcher(text);
        StringBuilder builder = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group(1).strip();
            String value = System.getenv(name);
            matcher.appendReplacement(builder, Matcher.quoteReplacement(value == null ? matcher.group(0) : value));
        }
        matcher.appendTail(builder);
        return builder.toString();
    }

    private String replacePlaceholders(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        StringBuilder builder = new StringBuilder();
        while (matcher.find()) {
            String token = matcher.group(0);
            String name = matcher.group(1);
            String value = valueOf(token, name);
            matcher.appendReplacement(builder, Matcher.quoteReplacement(value == null ? token : value));
        }
        matcher.appendTail(builder);
        return builder.toString();
    }

    /**
     * 解析一个占位符的值。
     *
     * @return 命中时返回值；<b>未命中返回 null</b>（调用方保持原样）
     * @throws VariableExpressionException 不是普通变量名（含表达式/函数调用）
     */
    private String valueOf(String token, String name) {
        if (name.isEmpty()) {
            throw new VariableExpressionException("Empty variable name in [" + token
                    + "]: write a plain variable name such as {{name}} (decision 3).");
        }
        if (!PLAIN_NAME.matcher(name).matches()) {
            // ${ENV(NAME)} 是**显式**的环境变量写法：replaceEnvForm 已经处理过命中的情况，
            // 走到这里说明这个名字没取到值 —— 与"未知名字"一样保持原样，不算非法表达式
            if (name.regionMatches(true, 0, "ENV(", 0, 4) && name.endsWith(")")) {
                return null;
            }
            throw new VariableExpressionException("Unsupported variable expression [" + token
                    + "]: only a plain variable name such as {{name}} is supported (decision 3).");
        }
        String value = scriptVariables.get(name);
        if (value != null) {
            return value;
        }
        value = commandLineVariables.get(name);
        if (value != null) {
            return value;
        }
        Matcher argvMatcher = ARGV_NAME.matcher(name);
        if (argvMatcher.matches()) {
            int index = Integer.parseInt(argvMatcher.group(1));
            if (index >= 1 && index <= argv.size()) {
                return argv.get(index - 1);
            }
            return null;
        }
        value = applyMapRules(token, name);
        if (value != null) {
            return value;
        }
        return System.getenv(name);
    }

    /** map 规则：先对整个占位符试，再对裸名字试；任何一次改写都算命中。 */
    private String applyMapRules(String token, String name) {
        if (mapRules.isEmpty()) {
            return null;
        }
        String byToken = applyRules(token);
        if (!byToken.equals(token)) {
            return byToken;
        }
        String byName = applyRules(name);
        if (!byName.equals(name)) {
            return byName;
        }
        return null;
    }

    private String applyRules(String text) {
        String current = text;
        for (int pass = 0; pass < MAX_MAP_PASSES; pass++) {
            String before = current;
            for (MapRule rule : mapRules) {
                current = rule.pattern().matcher(current).replaceAll(Matcher.quoteReplacement(rule.replacement()));
            }
            if (current.equals(before)) {
                return current;
            }
        }
        return current;
    }

}
