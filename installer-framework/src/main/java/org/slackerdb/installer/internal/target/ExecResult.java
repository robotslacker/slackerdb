package org.slackerdb.installer.internal.target;

import org.slackerdb.installer.internal.i18n.I18n;
/**
 * 一次命令执行的结果。
 *
 * @param exitCode 退出码；超时时为 -1
 * @param stdout   标准输出（UTF-8）
 * @param stderr   标准错误（UTF-8）
 * @param timedOut 是否因超时被终止
 */
public record ExecResult(int exitCode, String stdout, String stderr, boolean timedOut) {

    public boolean ok() {
        return exitCode == 0 && !timedOut;
    }

    public String out() {
        return stdout == null ? "" : stdout.trim();
    }

    public String err() {
        return stderr == null ? "" : stderr.trim();
    }

    /** stdout 第一行（去空白）；没有输出时为空串。 */
    public String firstLine() {
        return firstLineOf(out());
    }

    /** stderr 第一行（去空白），便于报告 {@code java -version} 这类写到 stderr 的输出。 */
    public String errFirstLine() {
        return firstLineOf(err());
    }

    /** 失败时抛出 {@link TargetException}，消息里带上描述、退出码和输出。 */
    public ExecResult orThrow(String description) {
        if (!ok()) {
            throw new TargetException(describeFailure(description));
        }
        return this;
    }

    public String describeFailure(String description) {
        String detail = !err().isEmpty() ? err() : out();
        if (detail.length() > 2000) {
            detail = detail.substring(detail.length() - 2000);
        }
        return description + (timedOut ? I18n.t("exec.timeout") : I18n.t("exec.exitCode", exitCode))
                + (detail.isEmpty() ? "" : "\n" + detail);
    }

    private static String firstLineOf(String s) {
        int nl = s.indexOf('\n');
        return (nl < 0 ? s : s.substring(0, nl)).trim();
    }
}
