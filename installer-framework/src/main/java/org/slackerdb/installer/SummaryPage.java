package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.engine.Redactor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 摘要页：列出全部设置（敏感值打码）与执行计划，可以保存响应文件。“下一步”显示为“开始安装”。
 *
 * <p>重载 {@link #summary()} 可以改变显示的内容。</p>
 */
public class SummaryPage extends InstallerPage {

    public SummaryPage() {
        setMessage(I18n.t("page.summary.message"));
        setNextLabel(I18n.t("page.summary.next"));
    }

    @Override
    protected String defaultTitle() {
        return I18n.t("page.summary.title");
    }

    /** 分组显示的设置：页面标题 → “标签：值”。 */
    public Map<String, List<String>> summary() {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (InstallerPage p : flow().visiblePages()) {
            List<String> lines = new ArrayList<>();
            for (Field f : p.getFields()) {
                if (!f.isValue() || !f.isSaved() || !f.isVisible(vars())) {
                    continue;
                }
                String v;
                if (f.isSecret()) {
                    v = getString(f.getKey()) == null ? I18n.t("page.summary.empty") : Redactor.MASK;
                } else if (f.getType() == Field.Type.BOOLEAN) {
                    v = getBool(f.getKey()) ? I18n.t("common.yes") : I18n.t("common.no");
                } else if (f.getType() == Field.Type.CHOICE) {
                    String raw = getString(f.getKey());
                    v = f.getChoices().getOrDefault(raw, raw);
                } else if (f.getType() == Field.Type.NODES) {
                    v = String.join("; ", getNodeList(f.getKey()).stream().map(Node::describe).toList());
                } else if (f.getType() == Field.Type.NODE_DIRS) {
                    v = String.join("; ", getNodeDirs(f.getKey()).stream().map(NodeDirs::describe).toList());
                } else {
                    v = getString(f.getKey());
                }
                lines.add(I18n.t("common.kv", f.getLabel(), (v == null ? "" : v)));
            }
            if (!lines.isEmpty()) {
                out.put(p.getTitle(), lines);
            }
        }
        return out;
    }
}
