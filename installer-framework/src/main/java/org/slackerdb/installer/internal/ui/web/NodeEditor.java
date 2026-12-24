package org.slackerdb.installer.internal.ui.web;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.radiobutton.RadioButtonGroup;
import com.vaadin.flow.component.textfield.PasswordField;
import com.vaadin.flow.component.textfield.TextField;
import org.slackerdb.installer.Node;
import org.slackerdb.installer.internal.flow.PageFlow;
import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.response.EnvRefs;
import org.slackerdb.installer.internal.target.TargetConnector;
import org.slackerdb.installer.internal.target.TargetPaths;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** 节点列表：逐个添加、编辑、删除。每个节点在对话框里填写操作系统、登录方式和程序目录。 */
final class NodeEditor {

    private final PageFlow flow;
    private final List<Node> nodes;
    private final VerticalLayout rows = new VerticalLayout();
    private final Consumer<List<Node>> onChange;

    private NodeEditor(PageFlow flow, List<Node> nodes, Consumer<List<Node>> onChange) {
        this.flow = flow;
        this.nodes = new ArrayList<>(nodes);
        this.onChange = onChange;
    }

    /** @param onChange 列表改变时调用；列表自己会重绘，不依赖页面刷新 */
    static Component create(String label, String help, String error, List<Node> nodes, PageFlow flow,
                            Consumer<List<Node>> onChange) {
        return new NodeEditor(flow, nodes, onChange).build(label, help, error);
    }

    private Component build(String label, String help, String error) {
        VerticalLayout v = new VerticalLayout();
        v.setPadding(false);
        v.setSpacing(false);
        v.getStyle().set("gap", "6px");
        Span title = new Span(label);
        title.getStyle().set("font-weight", "600");
        v.add(title);
        if (help != null) {
            v.add(small(help, "var(--lumo-secondary-text-color)"));
        }
        rows.setPadding(false);
        rows.setSpacing(false);
        rows.getStyle().set("gap", "6px");
        render();
        v.add(rows);
        if (error != null) {
            v.add(small(error, "var(--lumo-error-text-color)"));
        }
        return v;
    }

    private void render() {
        rows.removeAll();
        if (nodes.isEmpty()) {
            rows.add(small(I18n.t("web.node.none"), "var(--lumo-secondary-text-color)"));
        }
        for (int i = 0; i < nodes.size(); i++) {
            rows.add(row(i));
        }
        Button add = new Button(I18n.t("web.node.add"), e -> edit(-1));
        add.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_PRIMARY);
        HorizontalLayout buttons = new HorizontalLayout(add);
        if (nodes.stream().noneMatch(Node::isLocal)) {
            Button local = new Button(I18n.t("web.node.addLocal"), e -> replace(-1, Node.of(TargetConnector.LOCAL)));
            local.addThemeVariants(ButtonVariant.LUMO_SMALL);
            buttons.add(local);
        }
        rows.add(buttons);
    }

    private Component row(int index) {
        Node n = nodes.get(index);
        Span text = new Span(n.describe() + (n.isLocal() ? I18n.t("common.paren", I18n.t("web.node.local")) : ""));
        text.getStyle().set("flex", "1").set("overflow-wrap", "anywhere");
        Button edit = new Button(I18n.t("web.node.edit"), e -> edit(index));
        Button remove = new Button(I18n.t("web.node.remove"), e -> replace(index, null));
        edit.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        remove.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_ERROR);
        Div row = new Div(text, edit, remove);
        row.setWidthFull();
        row.getStyle().set("display", "flex").set("align-items", "center").set("gap", "8px").set("box-sizing", "border-box")
                .set("padding", "2px 10px").set("border", "1px solid var(--lumo-contrast-20pct)").set("border-radius", "6px");
        return row;
    }

    private static Span small(String text, String color) {
        Span s = new Span(text);
        s.getStyle().set("font-size", "var(--lumo-font-size-s)").set("color", color);
        return s;
    }

    /** index 为 -1 时追加；n 为 null 时删除。 */
    private void replace(int index, Node n) {
        if (index < 0) {
            nodes.add(n);
        } else if (n == null) {
            nodes.remove(index);
        } else {
            nodes.set(index, n);
        }
        render();
        onChange.accept(List.copyOf(nodes));
    }

    private String defaultDir(String os) {
        String id = flow.product().id();
        return Node.WINDOWS.equals(os) ? "C:\\" + id : "/opt/" + id;
    }

    /** 新节点的缺省值：除主机名外与上一个节点相同；这个列表里还没有时，取要安装的节点中的最后一个（如“添加节点”操作的已有节点）。 */
    private Node previous() {
        Node own = lastRemote(nodes);
        return own != null ? own : lastRemote(flow.nodeList());
    }

    static Node lastRemote(List<Node> list) {
        return list.stream().filter(n -> !n.isLocal()).reduce((a, b) -> b).orElse(null);
    }

    private void edit(int index) {
        Node old = index < 0 ? null : nodes.get(index);
        Node like = old != null ? old : previous();
        boolean local = old != null && old.isLocal();

        TextField host = field("web.node.host", old == null ? null : old.host());
        host.setReadOnly(local);
        RadioButtonGroup<String> os = new RadioButtonGroup<>();
        os.setLabel(I18n.t("web.node.os"));
        os.setItems(Node.LINUX, Node.WINDOWS);
        os.setItemLabelGenerator(o -> I18n.t("node.os." + o));
        os.setValue(like == null || like.os() == null ? old == null ? Node.LINUX : null : like.os());
        TextField user = field("page.nodes.sshUser", like == null ? null : like.user());
        user.setHelperText(I18n.t("page.nodes.sshUserHelp"));
        TextField port = field("page.nodes.sshPort", like == null || like.port() == null ? "22" : String.valueOf(like.port()));
        PasswordField password = password("page.nodes.password", like == null ? null : like.password());
        password.setHelperText(I18n.t("page.nodes.passwordHelp"));
        TextField key = field("page.nodes.keyFile", like == null ? null : like.keyFile());
        key.setHelperText(I18n.t("page.nodes.keyFileHelp"));
        PasswordField passphrase = password("page.nodes.passphrase", like == null ? null : like.keyPassphrase());
        passphrase.setHelperText(I18n.t("page.nodes.passphraseHelp"));
        TextField dir = field("web.node.dir", like != null && (old != null || like.dir() != null) ? like.dir()
                : defaultDir(os.getValue()));
        dir.setHelperText(I18n.t("web.node.dirHelp"));
        os.addValueChangeListener(e -> {
            // 另一种系统的写法，或还是它的缺省值：换成这种系统的缺省目录
            String d = dir.getValue();
            boolean windowsPath = d.matches("[A-Za-z]:.*");
            if (!d.isBlank() && !EnvRefs.isRef(d) && windowsPath != Node.WINDOWS.equals(e.getValue())) {
                dir.setValue(defaultDir(e.getValue()));
            }
        });

        VerticalLayout form = new VerticalLayout(host);
        form.setPadding(false);
        if (!local) {
            form.add(os, user, port, password, key, passphrase);
        }
        form.add(dir);
        Dialog d = new Dialog();
        d.setHeaderTitle(I18n.t(old == null ? "web.node.add" : "web.node.edit"));
        d.setWidth("520px");
        d.add(form);
        Button ok = new Button(I18n.t("web.node.save"), e -> {
            String h = host.getValue().strip();
            Integer p = portOf(port.getValue());
            host.setInvalid(false);
            boolean bad = false;
            if (h.isEmpty() || h.matches(".*[\\s,;].*")) {
                bad = invalid(host, I18n.t("vars.missing", I18n.t("web.node.host")));
            }
            for (int i = 0; i < nodes.size(); i++) {
                if (i != index && nodes.get(i).host().equals(h)) {
                    bad = invalid(host, I18n.t("web.node.duplicate", h));
                }
            }
            if (!local && p == null) {
                bad = invalid(port, I18n.t("node.badPort", port.getValue()));
            }
            String dv = dir.getValue().strip();
            if (!dv.isEmpty() && !EnvRefs.isRef(dv) && !TargetPaths.isAbsolute(dv)) {
                bad = invalid(dir, I18n.t("vars.notAbsolute", I18n.t("web.node.dir"), dv));
            }
            if (bad) {
                return;
            }
            Node n = TargetConnector.LOCAL.equals(h)
                    ? new Node(h, null, null, null, null, null, null, blank(dv))
                    : new Node(h, os.getValue(), p, blank(user.getValue()), blank(password.getValue()),
                            blank(key.getValue()), blank(passphrase.getValue()), blank(dv));
            d.close();
            replace(index, n);
        });
        ok.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        d.getFooter().add(new Button(I18n.t("common.cancel"), e -> d.close()), ok);
        d.open();
    }

    private static TextField field(String label, String value) {
        TextField t = new TextField(I18n.t(label));
        t.setValue(value == null ? "" : value);
        t.setWidthFull();
        return t;
    }

    private static PasswordField password(String label, String value) {
        PasswordField t = new PasswordField(I18n.t(label));
        t.setValue(value == null ? "" : value);
        t.setWidthFull();
        return t;
    }

    private static boolean invalid(TextField f, String message) {
        f.setErrorMessage(message);
        f.setInvalid(true);
        return true;
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static Integer portOf(String s) {
        try {
            int p = Integer.parseInt(s.strip());
            return p > 0 && p < 65536 ? p : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
