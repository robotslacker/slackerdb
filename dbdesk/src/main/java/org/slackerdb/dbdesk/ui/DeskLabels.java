package org.slackerdb.dbdesk.ui;

import java.util.LinkedHashMap;
import java.util.Map;

/** 浏览器端仪表板运行时（{@code desk-dashboard.ts}）的界面文案，按当前语言下发。 */
final class DeskLabels {

    private DeskLabels() {
    }

    static Map<String, String> dashboard() {
        // 键逐个写全，便于 I18nResourcesTest 检查资源文件里确实有
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("palette", I18n.t("desk.palette"));
        labels.put("bar", I18n.t("desk.bar"));
        labels.put("line", I18n.t("desk.line"));
        labels.put("kpi", I18n.t("desk.kpi"));
        labels.put("newWidget", I18n.t("desk.newWidget"));
        labels.put("noSource", I18n.t("desk.noSource"));
        labels.put("rows", I18n.t("desk.rows"));
        return labels;
    }
}
