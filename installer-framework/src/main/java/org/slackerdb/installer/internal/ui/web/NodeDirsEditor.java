package org.slackerdb.installer.internal.ui.web;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.value.ValueChangeMode;
import org.slackerdb.installer.NodeDirs;
import org.slackerdb.installer.internal.flow.PageFlow;
import org.slackerdb.installer.internal.i18n.I18n;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 选择节点并填写每个节点的目录：每个要安装的节点一行，勾选后可以填写地址和目录（每行一个）。
 * 填写一个节点的目录时，后面还没有填写的节点跟着使用相同的目录（各节点不同时再单独修改）。
 */
final class NodeDirsEditor {

    private final class Row {
        final String host;
        final Checkbox selected;
        final TextField address;
        final TextArea dirs;

        Row(PageFlow flow, String host, NodeDirs value) {
            this.host = host;
            boolean known = flow.nodes().contains(host);
            selected = new Checkbox(host + (known ? "" : I18n.t("common.paren", I18n.t("nodeDirs.gone"))), value != null);
            address = new TextField(I18n.t("nodeDirs.address"));
            address.setPlaceholder(host);
            address.setValue(value == null || value.address() == null ? "" : value.address());
            address.setValueChangeMode(ValueChangeMode.ON_CHANGE);
            dirs = new TextArea(I18n.t("nodeDirs.dirs"));
            dirs.setValue(value == null ? "" : String.join("\n", value.dirs()));
            dirs.setValueChangeMode(ValueChangeMode.ON_CHANGE);
            dirs.getStyle().set("flex", "1").set("min-width", "18em");
            enable();
            selected.addValueChangeListener(e -> {
                if (e.isFromClient()) {
                    if (selected.getValue() && dirs.isEmpty()) {
                        dirs.setValue(previousDirs(this));
                    }
                    enable();
                    changed();
                }
            });
            address.addValueChangeListener(e -> {
                if (e.isFromClient()) {
                    changed();
                }
            });
            dirs.addValueChangeListener(e -> {
                if (e.isFromClient()) {
                    follow(this, e.getOldValue(), e.getValue());
                    changed();
                }
            });
        }

        void enable() {
            address.setVisible(selected.getValue());
            dirs.setVisible(selected.getValue());
        }

        Component component() {
            selected.getStyle().set("min-width", "12em");
            Div row = new Div(selected, address, dirs);
            row.setWidthFull();
            row.getStyle().set("display", "flex").set("flex-wrap", "wrap").set("align-items", "baseline").set("gap", "12px")
                    .set("box-sizing", "border-box").set("padding", "4px 10px")
                    .set("border", "1px solid var(--lumo-contrast-20pct)").set("border-radius", "6px");
            return row;
        }
    }

    private final PageFlow flow;
    private final List<Row> rows = new ArrayList<>();
    private final Consumer<List<NodeDirs>> onChange;

    private NodeDirsEditor(PageFlow flow, List<NodeDirs> value, Consumer<List<NodeDirs>> onChange) {
        this.flow = flow;
        this.onChange = onChange;
        // 已经选中、后来从节点列表里去掉的也显示出来，用户可以取消勾选
        Set<String> hosts = new LinkedHashSet<>(flow.nodes());
        value.forEach(v -> hosts.add(v.host()));
        for (String h : hosts) {
            rows.add(new Row(flow, h, value.stream().filter(v -> v.host().equals(h)).findFirst().orElse(null)));
        }
    }

    static Component create(String label, String help, String error, List<NodeDirs> value, PageFlow flow,
                            Consumer<List<NodeDirs>> onChange) {
        NodeDirsEditor editor = new NodeDirsEditor(flow, value, onChange);
        VerticalLayout v = new VerticalLayout();
        v.setPadding(false);
        v.setSpacing(false);
        v.getStyle().set("gap", "6px");
        Span title = new Span(label);
        title.getStyle().set("font-weight", "600");
        v.add(title);
        if (help != null) {
            v.add(NodeEditor.small(help, "var(--lumo-secondary-text-color)"));
        }
        editor.rows.forEach(r -> v.add(r.component()));
        if (error != null) {
            v.add(NodeEditor.small(error, "var(--lumo-error-text-color)"));
        }
        return v;
    }

    /** 前面最近一个已填写目录、操作系统相同的节点的目录。 */
    private String previousDirs(Row row) {
        String found = "";
        for (Row r : rows) {
            if (r == row) {
                break;
            }
            if (r.selected.getValue() && !r.dirs.isEmpty() && sameOs(r, row)) {
                found = r.dirs.getValue();
            }
        }
        return found;
    }

    /** 后面没有填写过、或一直跟着这个节点的行，使用相同的目录。 */
    private void follow(Row from, String before, String now) {
        for (Row r : rows.subList(rows.indexOf(from) + 1, rows.size())) {
            String own = r.dirs.getValue();
            if (r.selected.getValue() && sameOs(from, r) && (own.isBlank() || own.equals(before))) {
                r.dirs.setValue(now);
            }
        }
    }

    private boolean sameOs(Row a, Row b) {
        return flow.isWindows(a.host) == flow.isWindows(b.host);
    }

    private void changed() {
        onChange.accept(rows.stream().filter(r -> r.selected.getValue())
                .map(r -> new NodeDirs(r.host, r.address.getValue().isBlank() ? null : r.address.getValue().strip(),
                        NodeDirs.parseDirs(r.dirs.getValue()))).toList());
    }
}
