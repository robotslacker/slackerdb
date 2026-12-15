package org.slackerdb.installer.internal.ui;

import org.slackerdb.installer.internal.i18n.I18n;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Pre;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.notification.NotificationVariant;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.value.ValueChangeMode;

/** 常用对话框（F-WEB-07）。 */
public final class Dialogs {

    private Dialogs() {
    }

    /** 确认框：点确定后执行 {@code onOk}。 */
    public static Dialog confirm(String title, String message, String okLabel, Runnable onOk) {
        Dialog d = new Dialog();
        d.setHeaderTitle(title);
        Div body = new Div(message);
        body.getStyle().set("white-space", "pre-wrap").set("max-width", "36em");
        d.add(body);
        Button cancel = new Button(I18n.t("common.cancel"), e -> d.close());
        Button ok = new Button(okLabel, e -> {
            d.close();
            onOk.run();
        });
        ok.addThemeVariants(ButtonVariant.PRIMARY);
        d.getFooter().add(cancel, ok);
        d.open();
        return d;
    }

    /** 危险操作确认：必须输入 {@code expected}（如数据库名）才能点确定。 */
    public static Dialog confirmByTyping(String title, String message, String expected, String okLabel,
                                         Runnable onOk) {
        Dialog d = new Dialog();
        d.setHeaderTitle(title);
        Div body = new Div(message);
        body.getStyle().set("white-space", "pre-wrap").set("max-width", "36em");
        TextField input = new TextField(I18n.t("dialog.typeToConfirm", expected));
        input.setWidthFull();
        d.add(body, input);
        Button cancel = new Button(I18n.t("common.cancel"), e -> d.close());
        Button ok = new Button(okLabel, e -> {
            d.close();
            onOk.run();
        });
        ok.addThemeVariants(ButtonVariant.PRIMARY, ButtonVariant.ERROR);
        ok.setEnabled(false);
        input.setValueChangeMode(ValueChangeMode.EAGER);
        input.addValueChangeListener(e -> ok.setEnabled(expected.equals(e.getValue())));
        d.getFooter().add(cancel, ok);
        d.open();
        input.focus();
        return d;
    }

    public static Dialog info(String title, Component... content) {
        Dialog d = new Dialog();
        d.setHeaderTitle(title);
        d.add(content);
        Button close = new Button(I18n.t("common.close"), e -> d.close());
        close.addThemeVariants(ButtonVariant.PRIMARY);
        d.getFooter().add(close);
        d.open();
        return d;
    }

    public static Dialog error(String title, String message) {
        Div body = new Div(message);
        body.getStyle().set("white-space", "pre-wrap").set("max-width", "40em");
        return info(title, body);
    }

    /** 等宽文本（日志、脚本、YAML）。 */
    public static Pre monospace(String text) {
        Pre p = new Pre(text);
        p.getStyle().set("max-height", "60vh").set("overflow", "auto").set("font-size", "0.85em")
                .set("white-space", "pre-wrap").set("margin", "0");
        return p;
    }

    public static void notifyError(String message) {
        Notification n = Notification.show(message, 6000, Notification.Position.TOP_CENTER);
        n.addThemeVariants(NotificationVariant.ERROR);
    }

    public static void notifyOk(String message) {
        Notification n = Notification.show(message, 3000, Notification.Position.TOP_CENTER);
        n.addThemeVariants(NotificationVariant.SUCCESS);
    }
}
