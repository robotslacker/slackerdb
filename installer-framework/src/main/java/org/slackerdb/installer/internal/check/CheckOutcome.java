package org.slackerdb.installer.internal.check;

import org.slackerdb.installer.internal.i18n.I18n;
/**
 * 某节点上某项检查的最终结论（报告与界面使用）。
 *
 * @param node        节点；集群级检查为 {@code *}
 * @param checkId     检查 id
 * @param description 检查说明
 * @param phase       阶段
 * @param severity    级别
 * @param result      结果
 * @param ignored     是否被响应文件豁免（仅 WARN）
 */
public record CheckOutcome(String node, String checkId, String description, Phase phase, Severity severity,
                           CheckResult result, boolean ignored) {

    /** 未通过、未豁免、且级别为 ERROR：阻断执行。 */
    public boolean blocking() {
        return !result.passed() && !ignored && severity == Severity.ERROR;
    }

    /** 需要在界面上提示（未通过且未豁免，或 INFO）。 */
    public boolean notable() {
        return (!result.passed() && !ignored) || severity == Severity.INFO;
    }

    public String statusLabel() {
        if (result.passed()) {
            return severity == Severity.INFO ? "INFO" : I18n.t("check.passed");
        }
        if (ignored) {
            return I18n.t("check.waived");
        }
        return severity.name();
    }
}
