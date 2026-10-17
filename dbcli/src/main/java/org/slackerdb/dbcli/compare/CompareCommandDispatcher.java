package org.slackerdb.dbcli.compare;

import org.slackerdb.dbcli.common.CommandOutcome;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * {@code _COMPARE} 的动作分派器：把 IR（{@code SqlIrVisitor.visitCompare} 的输出）变成"要打印的结果"。
 *
 * <p>七个 action 与累积状态：</p>
 * <pre>
 *   mask     _COMPARE MASKLINE "a"=>"b"   → 加一条 mask 规则（同一 source 不覆盖，保留第一次）
 *   nomask   _COMPARE NOMASKLINE "a"      → 删掉该 source 的 mask 规则
 *   skip     _COMPARE SKIPLINE "a"        → 加一条 skip 规则（去重）
 *   noskip   _COMPARE NOSKIPLINE "a"      → 删掉该 source 的 skip 规则
 *   set      _COMPARE SET ...             → 把 IR 的 compareOptions **累加**进当前选项；无参则打印当前设置
 *   reset    _COMPARE RESET               → 选项回默认值 + 清空全部 mask/skip 规则
 *   compare  _COMPARE a b [选项...]        → 本次请求的选项快照 + {@link FileComparer} + {@link CompareReporter}
 * </pre>
 *
 * <p>结果是 {@link CommandOutcome} 列表（与 {@code _SSH} 的 {@code SshCommandDispatcher} 同构）：
 * 状态行 → {@link CommandOutcome.Status}（{@code null} 表示无输出）、结果集 → {@link CommandOutcome.Table}、
 * 错误 → {@link CommandOutcome.Error}。设置表的标题（如 {@code "Current compare settings:"}）表示为
 * **紧邻在 Table 前面的一条 Status**，引擎按顺序输出即可得到正确的控制台文本。</p>
 *
 * <h2>错误文案（已冻结，测试逐字节断言）</h2>
 * <pre>
 *   ERROR: File &lt;f&gt; does not exist!            （先查 targetFile，再查 referenceFile）
 *   Unknown compare algorithm [&lt;大写的算法名&gt;]
 *   unknown compare option [&lt;key&gt;]              （小写 u；报错之后仍输出空结果，已处理的合法键仍然生效）
 *   Missed line number. Bad compare result. [&lt;row&gt;]
 * </pre>
 *
 * <h2>三处设计取舍（判定标准是语义正确 + 可解释）</h2>
 * <ol>
 *   <li><b>output 用本次请求的快照</b>：同一行 {@code _COMPARE} 上临时指定的 OUTPUT 立即生效，
 *       不会被"读累计状态"的写法吞掉。</li>
 *   <li><b>非 UTF-8 编码请求明确报错</b>：{@code set} 与 {@code compare} 两处都给出可读错误，
 *       而不是"按 UTF-8 读成乱码还报成功"，也不是让解码异常冒到顶层。</li>
 *   <li><b>非法正则与未知 action 明确报错</b>：非法 mask/skip 正则、未知 action 都给可读错误，
 *       不静默判为"不匹配/无输出" —— 静默会让使用者完全看不到原因，无从定位。</li>
 * </ol>
 *
 * <h2>路径解析</h2>
 * 相对路径基于**构造时传入的工作目录**（相对路径的基准是本次
 * 运行的工作目录）。本类只做
 * {@code workingDirectory.resolve(name)}。输出文件始终与目标文件同目录（{@link CompareReporter}）。
 * 引号**不剥离**：{@code _COMPARE "a.txt" "b.txt"} 的引号是路径的一部分，两边都是"文件不存在"。
 */
public final class CompareCommandDispatcher {

    /** IR 里可能出现的选项键（8 个；其它键算"未知选项"）。 */
    private static final Set<String> OPTION_KEYS = Set.of(
            "algorithm", "output", "mask", "case", "igblank", "trim", "workEncoding", "refEncoding");

    /** {@code _COMPARE SET} 打印的行序（固定顺序）。 */
    private static final List<String> OPTION_PRINT_ORDER = List.of(
            "algorithm", "output", "mask", "case", "igblank", "trim", "workEncoding", "refEncoding");

    /** 合法算法名（大小写无关）；{@code compare} 分支先解析 AUTO 再分派。 */
    private static final Set<String> ALGORITHMS = Set.of("auto", "lcs", "myers", "difflib");

    /** 选项默认值（用于 {@code _COMPARE SET} 的 "Default value" 列）。 */
    private static final CompareOptions DEFAULTS = new CompareOptions();

    private final Path workingDirectory;
    private final CompareOptions options = new CompareOptions();
    private final LineRules rules = new LineRules();

    /**
     * 当前请求的字符集（只支持 UTF-8）。
     *
     * <p>为什么由分派器持有而不是塞进 {@link CompareOptions}：{@code CompareOptions} 的
     * {@code unsupportedEncodingRequested} 是"一旦请求过非 UTF-8 就记住"的粘性字段（内核里只有
     * {@code reset()} 会清），照搬会让 {@code SET WORK ENCODING GBK; SET WORK ENCODING UTF-8;}
     * 之后仍然永远报错。这里自己记"最后一次 SET 的值"，于是
     * "改回 UTF-8"能真的恢复；内核的字段仍保留给直接调用内核的场景（{@code FileComparerTest} 锁的就是它）。</p>
     */
    private String workEncoding = "utf-8";
    private String refEncoding = "utf-8";

    public CompareCommandDispatcher(Path workingDirectory) {
        this.workingDirectory = workingDirectory;
    }

    /** 当前累积的选项（引擎/测试可读，例如日志）。**字符集不在这里**（只支持 UTF-8，见字段注释）。 */
    public CompareOptions options() {
        return options;
    }

    /** 当前累积的行规则（skip；mask 规则见指令表，不参与比较）。 */
    public LineRules rules() {
        return rules;
    }

    /** 执行一条 {@code _COMPARE} 命令。 */
    public List<CommandOutcome> execute(Map<String, Object> ir) {
        Object rawAction = ir.get("action");
        String action = rawAction == null ? "" : String.valueOf(rawAction);
        List<CommandOutcome> outcomes = new ArrayList<>();
        switch (action) {
            case "set" -> set(ir, outcomes);
            case "reset" -> {
                options.reset();
                rules.clear();
                workEncoding = "utf-8";
                refEncoding = "utf-8";
                outcomes.add(noOutput());
            }
            case "skip" -> addSkipRule(ir, outcomes);
            case "noskip" -> removeSkipRule(ir, outcomes);
            case "mask" -> addMaskRule(ir, outcomes);
            case "nomask" -> removeMaskRule(ir, outcomes);
            case "compare" -> compare(ir, outcomes);
            // 未知 action：明确报错（与 _SSH 分派器一致），不静默 yield 0 条
            default -> outcomes.add(new CommandOutcome.Error("Unsupported compare action [" + action + "]"));
        }
        return outcomes;
    }

    // ------------------------------------------------------------------ set / reset

    private void set(Map<String, Object> ir, List<CommandOutcome> outcomes) {
        Map<String, Object> requested = compareOptions(ir);
        if (requested.isEmpty()) {
            // SET 后面没跟任何选项 → 打印当前设置（契约 §6.1）
            printSettings(outcomes);
            return;
        }
        for (Map.Entry<String, Object> entry : requested.entrySet()) {
            if (!OPTION_KEYS.contains(entry.getKey())) {
                outcomes.add(new CommandOutcome.Error("unknown compare option [" + entry.getKey() + "]"));
                continue;
            }
            // 逐键覆盖：遇到未知键先报错，已处理的合法键仍然生效（故这里不提前 return）
            applyOption(entry.getKey(), entry.getValue(), outcomes);
        }
        // 无论有没有未知键，最后都产出"无输出"的一条结果
        outcomes.add(noOutput());
    }

    private void applyOption(String key, Object value, List<CommandOutcome> outcomes) {
        if ("workEncoding".equals(key) || "refEncoding".equals(key)) {
            String requested = String.valueOf(value);
            if ("workEncoding".equals(key)) {
                workEncoding = requested;
            } else {
                refEncoding = requested;
            }
            // 只支持 UTF-8 —— 非 UTF-8 立刻给可读错误（不静默忽略、也不等到读文件时才崩）
            if (!isUtf8(requested)) {
                outcomes.add(new CommandOutcome.Error(encodingError(key, requested)));
            }
            return;
        }
        options.applyIr(Map.of(key, value));
    }

    /** 与 {@code CompareOptions.recordEncoding} 同一套判定：大小写无关，{@code UTF8}/{@code UTF-8} 都算。 */
    private static boolean isUtf8(String encoding) {
        return encoding != null && "UTF8".equals(encoding.strip().toUpperCase(Locale.ROOT).replace("-", ""));
    }

    /** {@code _COMPARE SET}（无参）的三张表；标题用紧邻的 Status 行表示，见类注释。 */
    private void printSettings(List<CommandOutcome> outcomes) {
        outcomes.add(new CommandOutcome.Status("Current compare settings:"));
        List<List<Object>> settingRows = new ArrayList<>();
        for (String key : OPTION_PRINT_ORDER) {
            settingRows.add(List.<Object>of(key, displayValue(currentValue(key)), displayValue(defaultValue(key))));
        }
        outcomes.add(new CommandOutcome.Table(List.of("Option", "Current value", "Default value"), settingRows));

        if (rules.skipRuleCount() > 0) {
            outcomes.add(new CommandOutcome.Status("Skiplines:"));
            List<List<Object>> skipRows = new ArrayList<>();
            for (LineRules.Rule rule : rules.skipRules()) {
                skipRows.add(List.<Object>of(rule.source()));
            }
            outcomes.add(new CommandOutcome.Table(List.of("SkipPattern"), skipRows));
        }
        if (rules.maskRuleCount() > 0) {
            outcomes.add(new CommandOutcome.Status("Masklines:"));
            List<List<Object>> maskRows = new ArrayList<>();
            for (LineRules.Rule rule : rules.maskRules()) {
                maskRows.add(List.<Object>of(rule.source(), rule.target()));
            }
            outcomes.add(new CommandOutcome.Table(List.of("SourcePattern", "TargetPattern"), maskRows));
        }
    }

    /** "Current value" 列（编码用分派器自己记的值，见 {@link #workEncoding}）。 */
    private Object currentValue(String key) {
        return switch (key) {
            case "workEncoding" -> workEncoding;
            case "refEncoding" -> refEncoding;
            default -> optionValue(options, key);
        };
    }

    /** "Default value" 列。 */
    private static Object defaultValue(String key) {
        return switch (key) {
            case "workEncoding", "refEncoding" -> "utf-8";
            default -> optionValue(DEFAULTS, key);
        };
    }

    /**
     * 某个选项在给定 {@link CompareOptions} 下的值（{@code _COMPARE SET} 的 Current/Default 列）。
     *
     * <p>每一行都取**内部字段的正向值**，与脚本开关同名同义：{@code case} → 是否大小写敏感、
     * {@code trim} → 是否剥离首尾空白（默认 true）。</p>
     */
    private static Object optionValue(CompareOptions source, String key) {
        return switch (key) {
            case "algorithm" -> source.algorithm();
            case "output" -> source.output();
            case "mask" -> source.mask();
            case "case" -> source.caseSensitive();
            case "igblank" -> source.ignoreBlank();
            // SET TRIM ⇒ 剥离首尾空白为 true，直接显示内部字段
            case "trim" -> source.ignoreHeadTailBlank();
            default -> "";
        };
    }

    // ------------------------------------------------------------------ skip / mask 规则

    private void addSkipRule(Map<String, Object> ir, List<CommandOutcome> outcomes) {
        String source = pattern(ir, "source", outcomes);
        if (source == null) {
            return;
        }
        // 去重：同一 source 只登记一次
        if (!rules.skipSources().contains(source)) {
            try {
                rules.add(LineRules.Rule.Type.SKIP, source, null);
            } catch (IllegalArgumentException invalidPattern) {
                outcomes.add(new CommandOutcome.Error(invalidPattern.getMessage()));
            }
        }
        outcomes.add(noOutput());
    }

    private void removeSkipRule(Map<String, Object> ir, List<CommandOutcome> outcomes) {
        String source = pattern(ir, "source", outcomes);
        if (source == null) {
            return;
        }
        rules.add(LineRules.Rule.Type.UNSKIP, source, null);
        outcomes.add(noOutput());
    }

    private void addMaskRule(Map<String, Object> ir, List<CommandOutcome> outcomes) {
        // MASKLINE 的语义就是"把 source 按正则匹配到的内容换成 target"，因此这里把
        // source/target 的引号剥掉（`MASKLINE "a"=>"b"` 就是"把 a 替换成 b"），规则真正生效。
        String source = unquote(pattern(ir, "source", outcomes));
        if (source == null) {
            return;
        }
        String target = unquote(text(ir, "target"));
        // 重复声明同一 source 保留第一次
        boolean exists = rules.maskRules().stream().anyMatch(rule -> rule.source().equals(source));
        if (!exists) {
            try {
                rules.add(LineRules.Rule.Type.MASK, source, target == null ? "" : target);
            } catch (IllegalArgumentException invalidPattern) {
                outcomes.add(new CommandOutcome.Error(invalidPattern.getMessage()));
            }
        }
        outcomes.add(noOutput());
    }

    private void removeMaskRule(Map<String, Object> ir, List<CommandOutcome> outcomes) {
        String source = unquote(pattern(ir, "source", outcomes));
        if (source == null) {
            return;
        }
        rules.add(LineRules.Rule.Type.UNMASK, source, null);
        outcomes.add(noOutput());
    }

    /** 剥掉一层成对的引号（MASKLINE 的 source/target 在脚本里是带引号的字面量）。 */
    private static String unquote(String value) {
        if (value == null || value.length() < 2) {
            return value;
        }
        char first = value.charAt(0);
        char last = value.charAt(value.length() - 1);
        if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    /** 取规则的正则；缺失时给出明确错误（缺 key 不崩栈，只报一条可读错误）。 */
    private static String pattern(Map<String, Object> ir, String key, List<CommandOutcome> outcomes) {
        String value = text(ir, key);
        if (value == null) {
            outcomes.add(new CommandOutcome.Error("Missed compare pattern. Bad compare request."));
            return null;
        }
        return value;
    }

    // ------------------------------------------------------------------ compare

    private void compare(Map<String, Object> ir, List<CommandOutcome> outcomes) {
        String targetName = text(ir, "targetFile");
        String referenceName = text(ir, "referenceFile");

        // 本次请求的选项 = 当前选项的快照 + 本行给出的选项（按键覆盖快照）
        CompareOptions request = options.copy();
        Map<String, Object> overrides = new LinkedHashMap<>();
        String requestedWorkEncoding = workEncoding;
        String requestedRefEncoding = refEncoding;
        for (Map.Entry<String, Object> entry : compareOptions(ir).entrySet()) {
            switch (entry.getKey()) {
                // 字符集不进 CompareOptions（见 workEncoding 字段的注释），只影响本次请求
                case "workEncoding" -> requestedWorkEncoding = String.valueOf(entry.getValue());
                case "refEncoding" -> requestedRefEncoding = String.valueOf(entry.getValue());
                default -> {
                    if (OPTION_KEYS.contains(entry.getKey())) {
                        overrides.put(entry.getKey(), entry.getValue());
                    }
                    // 不在 8 个已知键里的选项在 compare 分支被静默忽略（只有 set 分支会报未知选项）
                }
            }
        }
        request.applyIr(overrides);

        // 检查顺序已冻结：先文件存在性、再字符集、最后才是算法分派；错误文案用**原始路径字符串**
        //（不做引号剥离，报错里就是脚本里写的那一串）
        if (targetName == null || !exists(workingDirectory, targetName)) {
            outcomes.add(new CommandOutcome.Error("ERROR: File " + targetName + " does not exist!"));
            return;
        }
        if (referenceName == null || !exists(workingDirectory, referenceName)) {
            outcomes.add(new CommandOutcome.Error("ERROR: File " + referenceName + " does not exist!"));
            return;
        }
        // 非 UTF-8 请求明确拒绝（不让解码异常冒到顶层）
        if (!isUtf8(requestedWorkEncoding)) {
            outcomes.add(new CommandOutcome.Error(encodingError("workEncoding", requestedWorkEncoding)));
            return;
        }
        if (!isUtf8(requestedRefEncoding)) {
            outcomes.add(new CommandOutcome.Error(encodingError("refEncoding", requestedRefEncoding)));
            return;
        }
        // 算法名：报错时用大写形式
        if (!ALGORITHMS.contains(request.algorithm())) {
            outcomes.add(new CommandOutcome.Error("Unknown compare algorithm ["
                    + request.algorithm().toUpperCase(Locale.ROOT) + "]"));
            return;
        }
        // AUTO 统一解析为 MYERS：MYERS 尊重 mask/case/trim，
        // 在大小输入上都比 LCS 省内存；不设"超过阈值就换算法"的分支，避免同一份输入因行数不同而改变
        // 比对结果。LCS/DIFFLIB 仍可用算法名显式指定。
        if ("auto".equals(request.algorithm())) {
            request.setAlgorithm(CompareOptions.ALGORITHM_MYERS);
        }

        Path target = workingDirectory.resolve(targetName);
        Path reference = workingDirectory.resolve(referenceName);
        try {
            CompareResult result = FileComparer.compare(reference, target, request, rules);
            CompareReporter reporter = new CompareReporter(result);
            if (result.identical()) {
                // 成功分支：只有状态行、没有表格（契约 §1.3：rows/headers 都是 None）
                outcomes.add(new CommandOutcome.Status(CompareReporter.STATUS_SUCCESSFUL));
                return;
            }
            // 先把三份输出都算出来，再一次性给出结果：中途 IO 失败（catch 分支）不会留下"半个表格"
            boolean consoleEnabled = request.output().contains(CompareOptions.OUTPUT_CONSOLE);
            CompareReporter.ConsoleResult console = consoleEnabled
                    ? reporter.console()
                    : CompareReporter.emptyConsole();
            if (request.output().contains(CompareOptions.OUTPUT_DIFF_FILE)) {
                reporter.writeDiffFile();
            }
            if (request.output().contains(CompareOptions.OUTPUT_HTML_FILE)) {
                reporter.writeHtmlFile(LocalDateTime.now());
            }
            outcomes.add(new CommandOutcome.Table(console.headers(), console.rows()));
            outcomes.add(new CommandOutcome.Status(console.status()));
            // console 只显示前 MAX_CONSOLE_ROWS 行（大输入时差异表会变成噪音，见 CompareReporter）：
            // 剩余条数必须显式说出来，否则"只看到 200 行"会被误读成"只有 200 处差异"
            if (consoleEnabled && reporter.hiddenDifferenceCount() > 0) {
                outcomes.add(new CommandOutcome.Status(reporter.hiddenDifferenceCount()
                        + " more differing lines are not shown "
                        + "(use _COMPARE SET OUTPUT DIFFFILE for the full list)."));
            }
        } catch (IOException | IllegalArgumentException | CompareReporter.CompareReportException failure) {
            outcomes.clear();
            outcomes.add(new CommandOutcome.Error(messageOf(failure)));
        }
    }

    // ------------------------------------------------------------------ 工具

    private static CommandOutcome noOutput() {
        return new CommandOutcome.Status(null);
    }

    /**
     * "这个相对路径指向的文件存在吗"。
     *
     * <p>路径串非法时（Windows 上 {@code _COMPARE "a.txt" "b.txt"} 的引号就是非法字符）按"文件不存在"
     * 处理 —— 引号不剥离，因此它在两边都是"文件不存在"（契约 §8）。</p>
     */
    private static boolean exists(Path workingDirectory, String name) {
        try {
            return Files.isRegularFile(workingDirectory.resolve(name));
        } catch (java.nio.file.InvalidPathException invalidPath) {
            return false;
        }
    }

    private static String encodingError(String key, String requested) {
        return "dbcli only supports UTF-8, but compare option [" + key + "] = [" + requested
                + "] was requested.";
    }

    private static String messageOf(Exception error) {
        String message = error.getMessage();
        return message == null || message.isEmpty() ? error.getClass().getSimpleName() : message;
    }

    private static Map<String, Object> compareOptions(Map<String, Object> ir) {
        Object value = ir.get("compareOptions");
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((key, item) -> copy.put(String.valueOf(key), item));
            return copy;
        }
        return Map.of();
    }

    private static String text(Map<String, Object> ir, String key) {
        Object value = ir.get(key);
        return value == null ? null : String.valueOf(value);
    }

    /**
     * 选项值在设置表里的显示形态：
     * 字符串原样、布尔 {@code True/False}、列表 {@code ['a', 'b']}。
     */
    private static String displayValue(Object value) {
        if (value instanceof String text) {
            return text;
        }
        if (value instanceof Boolean flag) {
            return flag ? "True" : "False";
        }
        if (value instanceof List<?> list) {
            StringBuilder builder = new StringBuilder("[");
            for (int index = 0; index < list.size(); index++) {
                if (index > 0) {
                    builder.append(", ");
                }
                builder.append('\'').append(list.get(index)).append('\'');
            }
            return builder.append(']').toString();
        }
        return String.valueOf(value);
    }
}
