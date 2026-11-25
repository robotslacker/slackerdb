package org.slackerdb.dbcli.job;

import java.util.Locale;

/**
 * 作业的错误策略（{@code _JOB CREATE <名字> script=… onerror=fail|continue}）。
 *
 * <p>为什么需要它：作业的终态由**子脚本的退出码**决定，而 dbcli 的普通脚本默认"错误只计数、
 * 退出码仍为 0"。因此一个 SQL 出错的作业脚本，如果自己没写 {@code _WHENEVER ERROR EXIT 1}，
 * 作业会被判成 {@code DONE}——编排层看到的是假成功。作业定义处给一个策略，比要求每个子脚本
 * 手写一行更可靠。</p>
 *
 * <ul>
 *   <li>{@link #FAIL}（<b>默认</b>）：子脚本里第一个错误按 {@code _WHENEVER ERROR EXIT 1} 收尾，
 *       作业退出码 1 → {@code FAILED}；</li>
 *   <li>{@link #CONTINUE}：保持旧行为（错误只计数，作业成败由脚本自己的 {@code _EXIT} 决定）。</li>
 * </ul>
 *
 * <p>这是**初始策略**：子脚本里显式写下的 {@code _WHENEVER ERROR EXIT n} / {@code CONTINUE} /
 * {@code FAIL} 仍然覆盖它（脚本作者最清楚这一段要不要继续）。进程模式下父进程把它翻译成
 * {@code --onerror <值>} 传给子进程。</p>
 */
public enum JobOnError {

    /** 第一个错误就结束子脚本，退出码 1（默认）。 */
    FAIL("fail"),

    /** 错误只计数，是否失败交给子脚本自己的退出码。 */
    CONTINUE("continue");

    /** 参数里的选项名（{@code _JOB CREATE <名字> script=… onerror=fail}）。 */
    public static final String OPTION = "onerror";

    private final String value;

    JobOnError(String value) {
        this.value = value;
    }

    /** 规范取值（小写）。 */
    public String optionValue() {
        return value;
    }

    /**
     * 解析 {@code onerror=} 的取值（大小写不敏感）；{@code null}/空 表示默认 {@link #FAIL}。
     *
     * @throws JobException 不是 {@code fail}/{@code continue}
     */
    public static JobOnError fromOption(String option) {
        if (option == null || option.isBlank()) {
            return FAIL;
        }
        return switch (option.strip().toLowerCase(Locale.ROOT)) {
            case "fail" -> FAIL;
            case "continue" -> CONTINUE;
            default -> throw new JobException(
                    "onerror must be 'fail' or 'continue', but was [" + option + "].");
        };
    }
}
