package org.slackerdb.dbcli.job;

import org.slackerdb.dbcli.common.UserNumber;

import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一个作业的定义：**要跑的脚本 + 脚本里可见的变量 + 运行选项 + 工作目录**。
 *
 * <p>与线程模型配套：作业不再是"一条命令行"，而是"在同一 JVM 里跑另一份脚本"。参数因此只有两种去处：</p>
 * <ul>
 *   <li>{@link #variables()}：子脚本里用 {@code ${名}} 取到的变量（{@code _SET @名} 也可改）；</li>
 *   <li>{@link #options()}：**运行选项**（{@code logon} 先在作业里连一次库、{@code profile} 先跑一段准备脚本、
 *       {@code logfile} 记作业自己的语句日志、{@code reference} 做 golden 比对）；
 *       这些不是变量，与命令行上的同名选项语义一致。</li>
 * </ul>
 *
 * <p>{@code mode} 与 {@code timeout} 也放在 {@link #options()} 里：它们是**编排参数**
 * （"父进程怎么管这个作业"），既不是子脚本的变量，也不透传给子进程的命令行。</p>
 *
 * @param name             作业名（脚本里引用它）
 * @param script           要跑的脚本（相对路径按 {@link #definitionDirectory()} → WORK → HOME 解析）
 * @param variables        子脚本可见的变量（保持插入顺序）
 * @param options          运行选项（保持插入顺序；含 {@code mode} 与 {@code timeout}）
 * @param workingDirectory 运行时 cwd（= WORK）；{@code _HOST}/相对写以它为准
 * @param definitionDirectory 定义作业的脚本所在目录（`_JOB CREATE/SET` 时捕获；用于相对脚本/输入解析）
 * @param sessionVariables fork 时从父 job 继承的 SESSION 快照（子 job 的修改不回传父/并行 job）
 */
public record JobSpec(String name, String script, Map<String, String> variables,
                      Map<String, String> options, Path workingDirectory, Path definitionDirectory,
                      Map<String, String> sessionVariables) {

    /** 兼容旧构造器：无 SESSION 快照。 */
    public JobSpec(String name, String script, Map<String, String> variables, Map<String, String> options,
                   Path workingDirectory, Path definitionDirectory) {
        this(name, script, variables, options, workingDirectory, definitionDirectory, Map.of());
    }

    /** 兼容旧构造器：定义目录 = 运行时目录。 */
    public JobSpec(String name, String script, Map<String, String> variables, Map<String, String> options,
                   Path workingDirectory) {
        this(name, script, variables, options, workingDirectory, workingDirectory, Map.of());
    }

    /** 作业运行时限的选项名（**秒**，允许小数；缺省表示不限时）。 */
    public static final String OPTION_TIMEOUT = "timeout";

    public JobSpec {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("作业名不能为空");
        }
        if (script == null || script.isBlank()) {
            throw new IllegalArgumentException("作业脚本不能为空");
        }
        variables = ordered(variables);
        options = ordered(options);
        sessionVariables = ordered(sessionVariables);
    }

    /** 执行层（{@code mode=thread} 默认 / {@code mode=process}）。 */
    public JobMode mode() {
        return JobMode.fromOption(options.get(JobMode.OPTION));
    }

    /**
     * 错误策略（{@code onerror=fail|continue}）。
     *
     * <p>缺省 {@link JobOnError#FAIL}：首个错误让作业以退出码 1 结束（{@code FAILED}）。
     * 进程模式会把它翻译成 {@code --onerror <值>} 传给子进程。</p>
     */
    public JobOnError onError() {
        return JobOnError.fromOption(options.get(JobOnError.OPTION));
    }

    /**
     * 运行时限（**秒**，允许小数）；{@code null} 表示不限时。
     *
     * <p>语义在两种模式下有区别：进程模式是**硬超时**
     * （到点杀整棵进程树），线程模式只能**协作式**（到点请求停止 + 中断线程）。</p>
     *
     * @throws UserNumber.InvalidNumberException 不是**正的有限秒数**
     *         （文案 {@code Invalid job [<名字>] timeout [...]}；NaN/Infinity 也在这里挡住）
     */
    public Double timeoutSeconds() {
        String value = options.get(OPTION_TIMEOUT);
        if (value == null || value.isBlank()) {
            return null;
        }
        return UserNumber.positiveSeconds("job [" + name + "] timeout", value);
    }

    /** 换运行时 cwd（{@code _JOB CREATE/SET} 时由管理器补上 WORK）。 */
    public JobSpec withWorkingDirectory(Path directory) {
        return new JobSpec(name, script, variables, options, directory, definitionDirectory,
                sessionVariables);
    }

    /** 换定义目录（`_JOB CREATE/SET` 时的当前脚本目录）。 */
    public JobSpec withDefinitionDirectory(Path directory) {
        return new JobSpec(name, script, variables, options, workingDirectory, directory,
                sessionVariables);
    }

    /** 换 SESSION 快照（{@code _JOB START} 时由父 job 的当前作用域补上）。 */
    public JobSpec withSessionVariables(Map<String, String> values) {
        return new JobSpec(name, script, variables, options, workingDirectory, definitionDirectory,
                values == null ? Map.of() : values);
    }

    /** 只读、定序的副本：{@code Map.copyOf} 不保证迭代顺序，而参数顺序是给人看的。 */
    private static Map<String, String> ordered(Map<String, String> values) {
        if (values == null || values.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }
}
