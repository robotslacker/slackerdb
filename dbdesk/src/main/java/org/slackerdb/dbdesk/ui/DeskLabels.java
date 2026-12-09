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
        labels.put("pie", I18n.t("desk.pie"));
        labels.put("scatter", I18n.t("desk.scatter"));
        labels.put("kpi", I18n.t("desk.kpi"));
        labels.put("table", I18n.t("desk.table"));
        labels.put("filter", I18n.t("desk.filter"));
        labels.put("tree", I18n.t("desk.tree"));
        labels.put("custom", I18n.t("desk.custom"));
        labels.put("newWidget", I18n.t("desk.newWidget"));
        labels.put("noSource", I18n.t("desk.noSource"));
        labels.put("rows", I18n.t("desk.rows"));
        labels.put("loading", I18n.t("desk.loading"));
        labels.put("truncated", I18n.t("desk.truncated"));
        labels.put("fetchFailed", I18n.t("desk.fetchFailed"));
        labels.put("page", I18n.t("desk.page"));
        labels.put("all", I18n.t("desk.all"));
        labels.put("vs", I18n.t("desk.vs"));
        labels.put("err.missingField", I18n.t("desk.err.missingField"));
        labels.put("err.unknownField", I18n.t("desk.err.unknownField"));
        labels.put("err.unknownType", I18n.t("desk.err.unknownType"));
        labels.put("err.missingOption", I18n.t("desk.err.missingOption"));
        labels.put("err.unsupported", I18n.t("desk.err.unsupported"));
        labels.put("err.render", I18n.t("desk.err.render"));
        labels.put("rowsFiltered", I18n.t("desk.rowsFiltered"));
        labels.put("truncatedLinked", I18n.t("desk.truncatedLinked"));
        labels.put("linkage", I18n.t("desk.linkage"));
        labels.put("clearLinkage", I18n.t("desk.clearLinkage"));
        labels.put("removeSelection", I18n.t("desk.removeSelection"));
        labels.put("pauseRefresh", I18n.t("desk.pauseRefresh"));
        labels.put("resumeRefresh", I18n.t("desk.resumeRefresh"));
        labels.put("refreshPaused", I18n.t("desk.refreshPaused"));
        labels.put("printedAt", I18n.t("desk.printedAt"));
        labels.put("noData", I18n.t("desk.noData"));
        return labels;
    }
}
