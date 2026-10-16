package org.slackerdb.dbcli.common;

import java.util.List;

/**
 * 一条脚本命令的执行结果项。
 *
 * <p>本类型原先内嵌在 {@code SshCommandDispatcher} 里（{@code _SSH} 的 21 个动作使用）；新增
 * {@code CompareCommandDispatcher} 后两个分派器要产出同一种结果，故抽到公共包。三种结果项：</p>
 * <ul>
 *   <li>{@link Status}：一行状态/输出文本，引擎按"状态行"输出。{@code text} 为 null 表示**无输出**。</li>
 *   <li>{@link Table}：结果集，引擎按"表格"输出。</li>
 *   <li>{@link Error}：错误，引擎据此计错误数并决定 {@code _WHENEVER ERROR} 行为。</li>
 * </ul>
 *
 * <p><b>为什么没有 {@code title}</b>：设置表的标题（如 {@code "Current compare settings:"}）本质是
 * "表头之上的一条状态行"，因此不需要单独的 title 字段：需要标题的调用方在 {@link Table} **前面**
 * 加一条 {@link Status}（见 {@code CompareCommandDispatcher} 的 {@code _COMPARE SET} 打印），
 * 保持本类型与 {@code _SSH} 一致。</p>
 */
public sealed interface CommandOutcome {

    /** 一行状态/输出文本；{@code text} 为 null 表示"无输出"。 */
    record Status(String text) implements CommandOutcome {
    }

    /** 结果集（SSH 的 {@code sftp_listdir}、{@code _COMPARE} 的差异表与设置表都会产生）。 */
    record Table(List<String> headers, List<List<Object>> rows) implements CommandOutcome {
    }

    /** 错误（引擎据此计错误数、决定 WHENEVER 行为）。 */
    record Error(String message) implements CommandOutcome {
    }
}
