package org.slackerdb.dbcli.engine.command;

import org.slackerdb.dbcli.assertion.AssertEvaluator;
import org.slackerdb.dbcli.engine.ScriptContext;
import org.slackerdb.dbcli.engine.SetOption;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * {@code _SET}：无参打印选项表；{@code _SET @名字 值} 定义脚本变量；其它则按 {@link SetOption} 校验并生效。
 *
 * <p>选项的默认值、类型、合法取值与"落到哪一层"全在 {@link SetOption}：这里只负责
 * "取值 → 校验 → 写进会话选项表 → 交给选项自己去 apply"，因此新增一个选项不需要改本类。</p>
 */
public final class SetCommand implements ScriptCommand {

    /** 变量作用域关键字（大小写不敏感）。不带作用域的 {@code _SET @x v} 等价 LOCAL。 */
    private static final Set<String> SCOPES = Set.of("GLOBAL", "SESSION", "LOCAL");

    /**
     * 取值器命名空间：值以这些前缀开头时，按"最近一条 SQL 的结果"求值（语法与 {@code _ASSERT} 相同），
     * 而不是存字面量。
     */
    private static final Pattern SELECTOR =
            Pattern.compile("(?i)^(RESULT|RUN|JOB|VAR|ENV|API)\\..+$");

    @Override
    public Set<String> names() {
        return Set.of("SET");
    }

    @Override
    public void execute(CommandCall call, Map<String, Object> ir) {
        ScriptContext context = call.context();
        Object rawOptionName = ir.get("optionName");
        if (rawOptionName == null) {
            printOptionTable(context);
            return;
        }
        String optionName = String.valueOf(rawOptionName);
        Object rawOptionValue = ir.get("optionValue");
        String scope = optionName.toUpperCase(java.util.Locale.ROOT);
        if (SCOPES.contains(scope)) {
            assignScopedVariable(call, scope, rawOptionValue);
            return;
        }
        if (optionName.startsWith("@")) {
            String variableName = optionName.substring(1);
            if (variableName.isEmpty()) {
                call.reportError("Variable name is missing for _SET.");
                return;
            }
            if (rawOptionValue == null) {
                call.reportError("Missing value for variable [" + variableName + "].");
                return;
            }
            String value = resolveValue(call, String.valueOf(rawOptionValue));
            if (value == null) {
                // 取值器求值失败：已经报过可读错误，不要再写一个空值
                return;
            }
            context.variables().setVariable(variableName, value);
            return;
        }
        SetOption option = SetOption.of(optionName);
        if (option == null) {
            call.reportError("Unknown set option [" + optionName + "].");
            return;
        }
        String normalized;
        try {
            normalized = option.validate(rawOptionValue == null ? "" : String.valueOf(rawOptionValue));
        } catch (SetOption.InvalidValueException invalidValue) {
            call.reportError(invalidValue.getMessage());
            return;
        }
        context.setOption(option.optionName(), normalized);
        try {
            // 落地点由选项自己负责（输出层/执行层）：不会出现"登记了但没人消费"的静默选项
            option.apply(context);
        } catch (RuntimeException applyFailed) {
            call.reportError(messageOf(applyFailed));
        }
    }

    /**
     * {@code _SET GLOBAL|SESSION|LOCAL @name value}：作用域只对变量有意义。
     *
     * <p>IR 把第一个 token 放进 {@code optionName}、其余用空格拼进 {@code optionValue}，
     * 因此这里再把赋值拆成“变量名 + 值”；值里允许空格，首尾成对引号会被去掉。</p>
     */
    private static void assignScopedVariable(CommandCall call, String scope, Object rawValue) {
        String assignment = rawValue == null ? "" : String.valueOf(rawValue).strip();
        if (assignment.isEmpty()) {
            call.reportError("Scope " + scope
                    + " requires a variable assignment: _SET " + scope + " @name value.");
            return;
        }
        int split = 0;
        while (split < assignment.length() && !Character.isWhitespace(assignment.charAt(split))) {
            split++;
        }
        String variableToken = assignment.substring(0, split);
        if (!variableToken.startsWith("@") || variableToken.length() == 1) {
            call.reportError("Scope " + scope
                    + " is only supported for variables (@name), not [" + variableToken + "].");
            return;
        }
        String variableName = variableToken.substring(1);
        String value = assignment.substring(split).strip();
        if (value.isEmpty()) {
            call.reportError("Missing value for variable [" + variableName + "].");
            return;
        }
        if (value.length() >= 2
                && ((value.startsWith("\"") && value.endsWith("\""))
                || (value.startsWith("'") && value.endsWith("'")))) {
            value = value.substring(1, value.length() - 1);
        }
        String resolved = resolveValue(call, value);
        if (resolved == null) {
            return;
        }
        value = resolved;
        try {
            switch (scope) {
                case "GLOBAL" -> call.context().variables().setGlobalVariable(variableName, value);
                case "SESSION" -> call.context().variables().setSessionVariable(variableName, value);
                default -> call.context().variables().setVariable(variableName, value);
            }
        } catch (RuntimeException cannotSet) {
            call.reportError(messageOf(cannotSet));
        }
    }

    /**
     * 把 {@code _SET} 的值变成最终字符串。
     *
     * <ol>
     *   <li>可选的单个前导 {@code =} 只是分隔符（{@code _SET @x = 5} 与 {@code _SET @x 5} 等价）；</li>
     *   <li>剩余文本形如取值器（{@code RESULT.*} / {@code RUN.*} / {@code JOB.*} / {@code VAR.*} /
     *       {@code ENV.*} / {@code API.*}）时，按最近一条 SQL 的结果求值；</li>
     *   <li>否则按字面量。</li>
     * </ol>
     *
     * @return 要写入变量的值；{@code null} 表示已经报错，调用方不要赋值
     */
    private static String resolveValue(CommandCall call, String raw) {
        String text = raw == null ? "" : raw.strip();
        String candidate = text.startsWith("=") ? text.substring(1).strip() : text;
        if (!SELECTOR.matcher(candidate).matches()) {
            return candidate;
        }
        try {
            Object selected = AssertEvaluator.select(candidate, call.context().assertModel());
            if (selected == null) {
                call.reportError("Selector [" + candidate + "] returned NULL.");
                return null;
            }
            return AssertEvaluator.textOf(selected);
        } catch (RuntimeException failure) {
            String message = failure.getMessage();
            call.reportError("Cannot evaluate selector [" + candidate + "]: "
                    + (message == null || message.isBlank() ? failure.getClass().getSimpleName() : message));
            return null;
        }
    }

    /** {@code _SET} 无参：{@code Option / Current value / Default value} 三列。 */
    private static void printOptionTable(ScriptContext context) {
        context.output().printStatus("Current set options:");
        List<List<Object>> rows = new ArrayList<>();
        for (String option : context.optionOrder()) {
            rows.add(List.of(option, String.valueOf(context.option(option)),
                    context.optionDefault(option)));
        }
        context.output().printTable(List.of("Option", "Current value", "Default value"), null, rows);
    }

    private static String messageOf(Throwable failure) {
        String message = failure == null ? null : failure.getMessage();
        return message == null || message.isBlank()
                ? (failure == null ? "unknown failure" : failure.getClass().getSimpleName())
                : message;
    }
}
