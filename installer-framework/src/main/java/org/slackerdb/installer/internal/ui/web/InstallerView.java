package org.slackerdb.installer.internal.ui.web;

import org.slackerdb.installer.internal.i18n.I18n;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.DetachEvent;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.GridVariant;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.H4;
import com.vaadin.flow.component.html.Paragraph;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.progressbar.ProgressBar;
import com.vaadin.flow.component.radiobutton.RadioButtonGroup;
import com.vaadin.flow.component.textfield.PasswordField;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.component.upload.Upload;
import com.vaadin.flow.component.upload.UploadI18N;
import com.vaadin.flow.data.value.ValueChangeMode;
import com.vaadin.flow.router.HasDynamicTitle;
import com.vaadin.flow.router.Route;
import org.slackerdb.installer.ComponentsPage;
import org.slackerdb.installer.Field;
import org.slackerdb.installer.FinishPage;
import org.slackerdb.installer.Host;
import org.slackerdb.installer.InstallPage;
import org.slackerdb.installer.InstallerPage;
import org.slackerdb.installer.Language;
import org.slackerdb.installer.LicensePage;
import org.slackerdb.installer.NodesPage;
import org.slackerdb.installer.ReadmePage;
import org.slackerdb.installer.Result;
import org.slackerdb.installer.SelectSoftwareTargetPage;
import org.slackerdb.installer.SummaryPage;
import org.slackerdb.installer.SystemCheckPage;
import org.slackerdb.installer.WelcomePage;
import org.slackerdb.installer.internal.check.CheckOutcome;
import org.slackerdb.installer.internal.check.Severity;
import org.slackerdb.installer.internal.cli.Reports;
import org.slackerdb.installer.internal.component.ComponentDef;
import org.slackerdb.installer.internal.component.ComponentManifest;
import org.slackerdb.installer.internal.config.Sizes;
import org.slackerdb.installer.internal.engine.NodeReport;
import org.slackerdb.installer.internal.engine.NodeStatus;
import org.slackerdb.installer.internal.engine.RunReport;
import org.slackerdb.installer.internal.flow.PageFlow;
import org.slackerdb.installer.internal.flow.PageStatus;
import org.slackerdb.installer.internal.flow.ResponseFiles;
import org.slackerdb.installer.internal.flow.UninstallForm;
import org.slackerdb.installer.internal.response.FieldError;
import org.slackerdb.installer.internal.response.ValidationErrors;
import org.slackerdb.installer.internal.ui.Dialogs;
import org.slackerdb.installer.internal.ui.Downloads;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 唯一的路由：把当前页面画出来。页面骨架固定：
 * <pre>
 * ┌ 产品名 版本 · 安装向导 ───────────────── 步骤 3 / 9 ┐
 * │ 导航（可见页面）│ 标题 / 说明 / 页面内容 / 问题     │
 * └ [取消] [保存响应文件]        [上一步] [下一步] [完成] ┘
 * </pre>
 * 页面内容：通用字段按类型渲染；许可、说明、组件、节点、系统检查、摘要、安装、完成页有专门的渲染。
 */
@Route("")
public class InstallerView extends VerticalLayout implements HasDynamicTitle {

    private final Div body = new Div();
    private Runnable listener;
    private String renderedKey;
    private Dialog questionDialog;
    private WebSession.Question shownQuestion;

    public InstallerView() {
        setSizeFull();
        setPadding(true);
        body.setWidthFull();
        add(body);
        render();
    }

    @Override
    public String getPageTitle() {
        return I18n.t("web.title", WebSession.runtime().product().displayName());
    }

    @Override
    protected void onAttach(AttachEvent event) {
        UI ui = event.getUI();
        listener = () -> ui.access(this::refresh);
        WebSession.addListener(listener);
    }

    @Override
    protected void onDetach(DetachEvent event) {
        if (listener != null) {
            WebSession.removeListener(listener);
        }
    }

    private PageFlow flow() {
        return WebSession.flow();
    }

    /** 只在“结构”变化时重画，避免打断正在输入的字段。 */
    private void refresh() {
        String key = renderKey();
        if (!key.equals(renderedKey)) {
            render();
        }
        showQuestion();
    }

    private String renderKey() {
        UninstallForm uf = WebSession.uninstallForm();
        if (uf != null) {
            PageFlow.InstallRun run = flow().uninstallRun();
            return "U|" + I18n.language() + "|" + WebSession.busy() + "|" + WebSession.exited() + "|"
                    + System.identityHashCode(uf) + "|" + uf.isCluster() + "|"
                    + (run == null ? "-" : System.identityHashCode(run) + "|" + WebSession.version());
        }
        PageFlow f = flow();
        InstallerPage p = f.currentPage();
        StringBuilder sb = new StringBuilder();
        sb.append(I18n.language()).append('|').append(System.identityHashCode(p)).append('|').append(System.identityHashCode(f)).append('|').append(f.currentIndex()).append('|')
                .append(WebSession.busy()).append('|').append(WebSession.exited()).append('|')
                .append(p.getTitle()).append('|').append(p.getMessage()).append('|').append(p.getNextLabel());
        for (InstallerPage.Button b : InstallerPage.Button.values()) {
            sb.append('|').append(p.getButton(b));
        }
        PageStatus st = f.status(p);
        sb.append('|').append(st.fieldErrors()).append('|').append(st.messages());
        for (Field fd : p.getFields()) {
            if (fd.isVisible(f.vars())) {
                sb.append('|').append(fd.getKey());
            }
        }
        for (InstallerPage vp : f.visiblePages()) {
            sb.append('#').append(vp.getTitle());
        }
        if (p instanceof SystemCheckPage) {
            sb.append('|').append(System.identityHashCode(f.checkReport()));
        }
        if (p instanceof ComponentsPage) {
            sb.append('|').append(f.vars().getList(ComponentsPage.COMPONENTS));
        }
        if (p instanceof InstallPage || p instanceof FinishPage) {
            sb.append('|').append(WebSession.version());
        }
        return sb.toString();
    }

    private void render() {
        renderedKey = renderKey();
        body.removeAll();
        Language lang = I18n.language();
        if (!lang.locale().equals(getLocale())) {
            getUI().ifPresent(ui -> ui.setLocale(lang.locale()));
        }
        getElement().executeJs("document.documentElement.lang=$0;document.title=$1", lang.code(), getPageTitle());
        if (WebSession.exited()) {
            body.add(new H2(I18n.t("web.exited")), new Paragraph(I18n.t("web.canClose")));
            return;
        }
        PageFlow f = flow();
        if (WebSession.uninstallForm() != null) {
            renderUninstall(f, WebSession.uninstallForm());
            return;
        }
        InstallerPage page = f.currentPage();
        List<InstallerPage> visible = f.visiblePages();

        // 头部
        Span title = new Span(I18n.t("web.header", f.product().displayName(), f.product().version()));
        title.getStyle().set("font-weight", "600").set("font-size", "1.15em");
        int step = visible.indexOf(page) + 1;
        Span steps = new Span(I18n.t("web.step", step, visible.size()));
        HorizontalLayout header = new HorizontalLayout(title, steps, languageSwitch(f));
        header.setWidthFull();
        header.expand(title);
        header.setAlignItems(FlexComponent.Alignment.CENTER);
        header.getStyle().set("border-bottom", "1px solid var(--vaadin-border-color, #ddd)").set("padding-bottom", "0.5em");

        // 导航
        VerticalLayout nav = new VerticalLayout();
        nav.setPadding(false);
        nav.setSpacing(false);
        nav.setWidth("13em");
        List<InstallerPage> all = f.pages();
        for (InstallerPage vp : visible) {
            int index = all.indexOf(vp);
            boolean current = vp == page;
            boolean visited = f.visited(index);
            Button b = new Button((current ? "▶ " : visited ? "✓ " : "   ") + vp.getTitle());
            b.addThemeVariants(ButtonVariant.TERTIARY);
            b.getStyle().set("justify-content", "flex-start");
            if (current) {
                b.getStyle().set("font-weight", "700");
            }
            boolean canGoBack = visited && !current && !(page instanceof InstallPage) && !(page instanceof FinishPage);
            b.setEnabled(canGoBack && !WebSession.busy());
            b.addClickListener(e -> WebSession.submit(I18n.t("web.goingBack"), () -> f.back(index)));
            nav.add(b);
        }

        // 内容
        VerticalLayout content = new VerticalLayout();
        content.setPadding(false);
        content.setMaxWidth("64em");
        content.add(new H2(page.getTitle()));
        if (page.getMessage() != null && !page.getMessage().isBlank()) {
            Div msg = new Div(page.getMessage());
            msg.getStyle().set("white-space", "pre-wrap");
            content.add(msg);
        }
        try {
            content.add(pageBody(f, page));
        } catch (RuntimeException e) {
            content.add(problem(Result.error(I18n.t("web.renderError", PageFlow.rootMessage(e)))));
        }
        PageStatus st = f.status(page);
        for (Result r : st.messages()) {
            content.add(problem(r));
        }
        if (WebSession.busy()) {
            ProgressBar bar = new ProgressBar();
            bar.setIndeterminate(true);
            bar.setWidth("20em");
            content.add(new HorizontalLayout(bar, new Span(WebSession.busyText() == null ? I18n.t("web.busy") : WebSession.busyText())));
        }
        content.add(footer(f, page));

        HorizontalLayout main = new HorizontalLayout(nav, content);
        main.setWidthFull();
        main.expand(content);
        body.add(header, main);
    }

    // ================================================================== 页脚

    private Component footer(PageFlow f, InstallerPage page) {
        boolean busy = WebSession.busy();
        HorizontalLayout left = new HorizontalLayout();
        HorizontalLayout right = new HorizontalLayout();

        InstallerPage.ButtonState cancel = page.getButton(InstallerPage.Button.CANCEL);
        if (cancel.visible()) {
            Button b = new Button(I18n.t("common.cancel"), e -> WebSession.submit("…", () -> {
                if (f.cancel()) {
                    WebSession.exit();
                }
            }));
            b.addThemeVariants(ButtonVariant.TERTIARY);
            b.setEnabled(cancel.enabled() && !busy);
            left.add(b);
        }
        boolean beforeInstall = !(page instanceof InstallPage) && !(page instanceof FinishPage)
                && !(page instanceof WelcomePage);
        if (beforeInstall) {
            Button save = new Button(I18n.t("web.save"), e -> saveDialog(f));
            save.addThemeVariants(ButtonVariant.TERTIARY);
            save.setEnabled(!busy);
            left.add(save);
        }

        InstallerPage.ButtonState prev = page.getButton(InstallerPage.Button.PREV);
        if (prev.visible()) {
            Button b = new Button(I18n.t("web.prev"), e -> WebSession.submit("…", f::prev));
            b.setEnabled(prev.enabled() && !busy);
            right.add(b);
        }
        InstallerPage.ButtonState next = page.getButton(InstallerPage.Button.NEXT);
        boolean nextEnabled = next.enabled();
        if (page instanceof InstallPage ip) {
            nextEnabled = ip.isFinished();
        }
        if (next.visible()) {
            String label = page.getNextLabel() != null ? page.getNextLabel() : I18n.t("web.next");
            Button b = new Button(label, e -> {
                if (page instanceof SummaryPage) {
                    Dialogs.confirm(I18n.t("page.summary.next"), I18n.t("web.startConfirm"),
                            I18n.t("page.summary.next"), () -> WebSession.submit(I18n.t("web.preparing"), f::next));
                } else {
                    WebSession.submit(I18n.t("web.checking"), f::next);
                }
            });
            b.addThemeVariants(ButtonVariant.PRIMARY);
            b.setEnabled(nextEnabled && !busy);
            right.add(b);
        }
        InstallerPage.ButtonState finish = page.getButton(InstallerPage.Button.FINISH);
        if (finish.visible()) {
            Button b = new Button(I18n.t("page.finish.title"), e -> WebSession.submit("…", () -> {
                if (page instanceof FinishPage fp) {
                    f.run(fp::onFinish);
                }
                WebSession.exit();
            }));
            b.addThemeVariants(ButtonVariant.PRIMARY);
            b.setEnabled(finish.enabled() && !busy);
            right.add(b);
        }
        Div spacer = new Div();
        HorizontalLayout footer = new HorizontalLayout(left, spacer, right);
        footer.setWidthFull();
        footer.expand(spacer);
        footer.getStyle().set("border-top", "1px solid var(--vaadin-border-color, #ddd)").set("padding-top", "0.5em")
                .set("margin-top", "1em");
        return footer;
    }

    private void saveDialog(PageFlow f) {
        int missing = f.missingCount();
        String yaml = f.responseFile(ResponseFiles.Mode.SAVE);
        String name = f.product().id() + "-install.yaml";
        Dialogs.info(I18n.t("web.save"),
                new Paragraph(missing > 0 ? I18n.t("web.save.incomplete", missing)
                        : I18n.t("web.save.complete")),
                new Paragraph(I18n.t("web.save.secrets")),
                Downloads.text(name, yaml, I18n.t("web.download", name)),
                Dialogs.monospace(yaml));
    }

    private void showQuestion() {
        WebSession.Question q = WebSession.question();
        if (q == shownQuestion) {
            return;
        }
        if (questionDialog != null) {
            questionDialog.close();
            questionDialog = null;
        }
        shownQuestion = q;
        if (q == null) {
            return;
        }
        Dialog d = new Dialog();
        d.setHeaderTitle(I18n.t("web.confirm.title"));
        d.setCloseOnEsc(false);
        d.setCloseOnOutsideClick(false);
        Div text = new Div(q.message());
        text.getStyle().set("white-space", "pre-wrap").set("max-width", "36em");
        d.add(text);
        Button no = new Button(I18n.t("common.no"), e -> {
            d.close();
            WebSession.answer(false);
        });
        Button yes = new Button(I18n.t("common.yes"), e -> {
            d.close();
            WebSession.answer(true);
        });
        yes.addThemeVariants(ButtonVariant.PRIMARY);
        d.getFooter().add(no, yes);
        d.open();
        questionDialog = d;
    }

    // ================================================================== 页面内容

    private Component pageBody(PageFlow f, InstallerPage page) {
        VerticalLayout root = new VerticalLayout();
        root.setPadding(false);
        if (page instanceof WelcomePage w) {
            if (w.isAllowLoadResponseFile()) {
                root.add(welcome(f));
            }
            if (w.isAllowUninstall()) {
                root.add(uninstallEntry());
            }
        } else if (page instanceof LicensePage lp) {
            root.add(textBox(lp.getLicenseText(), "50vh"));
        } else if (page instanceof ReadmePage rp) {
            root.add(textBox(rp.getText(), "60vh"));
        } else if (page instanceof ComponentsPage) {
            root.add(components(f));
        } else if (page instanceof SystemCheckPage cp) {
            root.add(checks(f, cp));
        } else if (page instanceof SummaryPage sp) {
            root.add(summary(f, sp));
        } else if (page instanceof InstallPage) {
            root.add(progress(f));
        } else if (page instanceof FinishPage fp) {
            root.add(finish(fp));
        }
        Map<String, String> errors = f.status(page).fieldErrors();
        for (Field field : page.getFields()) {
            if (page instanceof ComponentsPage && ComponentsPage.COMPONENTS.equals(field.getKey())) {
                if (errors.containsKey(field.getKey())) {
                    root.add(problem(Result.error(errors.get(field.getKey()))));
                }
                continue;
            }
            if (field.isVisible(f.vars())) {
                root.add(field(f, field, errors.get(field.getKey())));
            }
        }
        if (page instanceof NodesPage) {
            root.add(testConnection(f));
        }
        if (page instanceof SelectSoftwareTargetPage && f.nodeList().stream().anyMatch(n -> n.dir() != null)) {
            root.add(strong(I18n.t("web.target.nodeDirs")));
            root.add(problem(Result.info(String.join("\n", f.nodeList().stream()
                    .map(n -> I18n.t("common.kv", n.host(), n.dir() == null ? I18n.t("web.target.commonDir") : n.dir())).toList()))));
        }
        return root;
    }

    private Component field(PageFlow f, Field field, String error) {
        String key = field.getKey();
        Object raw = f.vars().raw(key);
        String text = raw == null ? "" : raw instanceof List<?> l
                ? String.join("\n", l.stream().map(String::valueOf).toList()) : String.valueOf(raw);
        Component c;
        switch (field.getType()) {
            case LABEL -> {
                Div d = new Div(field.getLabel());
                d.getStyle().set("white-space", "pre-wrap");
                return d;
            }
            case SECTION -> {
                return new H4(field.getLabel());
            }
            case BUTTON -> {
                Button b = new Button(field.getLabel(), e -> WebSession.submit(field.getLabel(), () -> {
                    InstallerPage p = f.currentPage();
                    f.status(p).clear();
                    Result r = f.call(() -> field.getHandler().get());
                    if (r != null) {
                        f.status(p).message(r);
                    }
                }));
                b.setEnabled(!WebSession.busy());
                return b;
            }
            case NODES -> {
                return NodeEditor.create(field.getLabel(), field.getHelp(), error, f.vars().getNodeList(key), f,
                        list -> f.vars().set(key, list));
            }
            case NODE_DIRS -> {
                return NodeDirsEditor.create(field.getLabel(), field.getHelp(), error, f.vars().getNodeDirs(key), f,
                        list -> f.vars().set(key, list));
            }
            case BOOLEAN -> {
                Checkbox cb = new Checkbox(field.getLabel(), f.vars().getBool(key));
                cb.setReadOnly(field.isReadOnly());
                cb.addValueChangeListener(e -> {
                    if (e.isFromClient()) {
                        f.vars().set(key, e.getValue());
                    }
                });
                if (error != null) {
                    VerticalLayout v = new VerticalLayout(cb, problem(Result.error(error)));
                    v.setPadding(false);
                    return v;
                }
                if (field.getHelp() != null) {
                    cb.setTooltipText(field.getHelp());
                }
                return cb;
            }
            case CHOICE -> {
                RadioButtonGroup<String> g = new RadioButtonGroup<>(field.getLabel());
                Map<String, String> choices = field.getChoices();
                g.setItems(new ArrayList<>(choices.keySet()));
                Map<String, String> unavailable = new java.util.HashMap<>();
                choices.keySet().forEach(v -> {
                    String why = f.call(() -> field.unavailableReason(v));
                    if (why != null) {
                        unavailable.put(v, why);
                    }
                });
                g.setItemLabelGenerator(v -> choices.getOrDefault(v, v)
                        + (unavailable.containsKey(v) ? I18n.t("common.paren", unavailable.get(v)) : ""));
                g.setItemEnabledProvider(v -> !unavailable.containsKey(v));
                g.setValue(choices.containsKey(text) ? text : null);
                g.setReadOnly(field.isReadOnly());
                g.addThemeName("vertical");
                g.addValueChangeListener(e -> {
                    if (e.isFromClient()) {
                        f.vars().set(key, e.getValue());
                    }
                });
                if (error != null) {
                    g.setInvalid(true);
                    g.setErrorMessage(error);
                }
                if (field.getHelp() != null) {
                    g.setHelperText(field.getHelp());
                }
                return g;
            }
            case TEXTAREA, LIST -> {
                TextArea a = new TextArea(field.getLabel());
                a.setValue(text);
                a.setWidth("36em");
                a.setMinHeight("6em");
                a.setValueChangeMode(ValueChangeMode.ON_CHANGE);
                a.addValueChangeListener(e -> f.vars().set(key, e.getValue()));
                c = a;
                decorate(a, field, error);
                a.setHelperText(helper(field));
                if (error != null) {
                    a.setInvalid(true);
                    a.setErrorMessage(error);
                }
                a.setReadOnly(field.isReadOnly());
                return c;
            }
            case PASSWORD -> {
                PasswordField p = new PasswordField(field.getLabel());
                p.setValue(text);
                p.setWidth("24em");
                p.setValueChangeMode(ValueChangeMode.ON_CHANGE);
                p.addValueChangeListener(e -> f.vars().set(key, e.getValue()));
                p.setHelperText(field.getHelp() != null ? field.getHelp() : I18n.t("web.field.secretHelp"));
                if (error != null) {
                    p.setInvalid(true);
                    p.setErrorMessage(error);
                }
                p.setReadOnly(field.isReadOnly());
                return p;
            }
            default -> {
                TextField t = new TextField(field.getLabel());
                t.setValue(text);
                t.setWidth(switch (field.getType()) {
                    case PORT, INTEGER -> "10em";
                    case SIZE -> "12em";
                    case DIRECTORY, FILE -> "36em";
                    default -> "24em";
                });
                t.setValueChangeMode(ValueChangeMode.ON_CHANGE);
                t.addValueChangeListener(e -> f.vars().set(key, e.getValue()));
                decorate(t, field, error);
                return t;
            }
        }
    }

    private static void decorate(TextField t, Field field, String error) {
        if (field.getPlaceholder() != null) {
            t.setPlaceholder(field.getPlaceholder());
        } else if (field.getDefaultValue() != null) {
            t.setPlaceholder(String.valueOf(field.getDefaultValue()));
        }
        t.setHelperText(helper(field));
        t.setReadOnly(field.isReadOnly());
        t.setRequiredIndicatorVisible(field.isRequired());
        if (error != null) {
            t.setInvalid(true);
            t.setErrorMessage(error);
        }
    }

    private static void decorate(TextArea t, Field field, String error) {
        if (field.getPlaceholder() != null) {
            t.setPlaceholder(field.getPlaceholder());
        }
        t.setRequiredIndicatorVisible(field.isRequired());
    }

    private static String helper(Field field) {
        String h = field.getHelp();
        String typeHint = switch (field.getType()) {
            case SIZE -> I18n.t("web.field.sizeHint");
            case LIST -> I18n.t("web.field.listHint");
            case DIRECTORY -> I18n.t("web.field.dirHint");
            default -> null;
        };
        if (h == null) {
            return typeHint;
        }
        return typeHint == null ? h : I18n.t("web.field.helpWithHint", h, typeHint);
    }

    private static Component problem(Result r) {
        Div d = new Div(r.message());
        String color = switch (r.level()) {
            case ERROR -> "var(--lumo-error-text-color, #c62828)";
            case WARN -> "var(--lumo-warning-text-color, #b26a00)";
            default -> "var(--lumo-secondary-text-color, #555)";
        };
        d.getStyle().set("white-space", "pre-wrap").set("color", color);
        return d;
    }

    private static Component textBox(String text, String height) {
        var p = Dialogs.monospace(text);
        p.setWidthFull();
        p.getStyle().set("max-height", height).set("border", "1px solid var(--vaadin-border-color, #ddd)")
                .set("padding", "0.75em");
        return p;
    }

    private static Component strong(String text) {
        Span s = new Span(text);
        s.getStyle().set("font-weight", "600");
        return s;
    }

    // ------------------------------------------------------------------ 语言

    /** 右上角的语言切换：当前语言是加粗的文字，其他语言是按钮；切换后页面重新创建，已填写的值保留。 */
    private Component languageSwitch(PageFlow f) {
        HorizontalLayout box = new HorizontalLayout();
        box.setSpacing(false);
        box.setAlignItems(FlexComponent.Alignment.CENTER);
        Language[] all = Language.values();
        for (int i = 0; i < all.length; i++) {
            Language l = all[i];
            if (i > 0) {
                box.add(new Span("|"));
            }
            if (l == I18n.language()) {
                Span cur = new Span(l.nativeName());
                cur.getElement().setAttribute("lang", l.code());
                cur.getElement().setAttribute("data-lang-current", l.code());
                cur.getStyle().set("font-weight", "700").set("padding", "0 0.6em").set("font-size", "var(--lumo-font-size-s, 0.875rem)");
                box.add(cur);
                continue;
            }
            Button b = new Button(l.nativeName());
            b.addThemeVariants(ButtonVariant.TERTIARY, ButtonVariant.SMALL);
            b.getElement().setAttribute("lang", l.code());
            b.getElement().setAttribute("data-lang", l.code());
            b.setEnabled(!WebSession.busy());
            b.addClickListener(e -> WebSession.submit("…", () -> f.setLanguage(l)));
            box.add(b);
        }
        return box;
    }

    // ------------------------------------------------------------------ 欢迎页

    private Component welcome(PageFlow f) {
        VerticalLayout v = new VerticalLayout();
        v.setPadding(false);
        v.add(new H4(I18n.t("web.load.title")));
        v.add(new Paragraph(I18n.t("web.load.message")));
        Upload upload = new Upload(event -> {
            String text;
            try (var in = event.getInputStream()) {
                text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            String name = event.getFileName();
            WebSession.submit(I18n.t("web.load.loading", name), () -> {
                ValidationErrors errors = f.load(text);
                StringBuilder sb = new StringBuilder(I18n.t("web.load.loaded", name));
                if (!errors.isEmpty()) {
                    sb.append("\n").append(errors.has(FieldError.Kind.UNKNOWN) ? I18n.t("web.load.unused") : "")
                            .append(errors.render("  "));
                }
                f.status(f.currentPage()).message(errors.isEmpty() ? Result.info(sb.toString()) : Result.warn(sb.toString()));
            });
        });
        upload.setI18n(new UploadI18N()
                .setAddFiles(new UploadI18N.AddFiles().setOne(I18n.t("web.upload.button")).setMany(I18n.t("web.upload.button")))
                .setDropFiles(new UploadI18N.DropFiles().setOne(I18n.t("web.upload.drop")).setMany(I18n.t("web.upload.drop"))));
        acceptResponseFile(upload);
        v.add(upload);
        return v;
    }

    /** 只接受一个响应文件；Upload 自己不显示拒绝的原因，这里给出提示。 */
    private static void acceptResponseFile(Upload upload) {
        upload.setAcceptedFileExtensions(".yaml", ".yml");
        upload.setMaxFiles(1);
        upload.addFileRejectedListener(e -> Dialogs.notifyError(I18n.t("web.upload.rejected", e.getFileName())));
    }

    // ------------------------------------------------------------------ 卸载

    /** 欢迎页上的入口。 */
    private Component uninstallEntry() {
        VerticalLayout v = new VerticalLayout();
        v.setPadding(false);
        v.add(new H4(I18n.t("web.uninstall.entryTitle")));
        v.add(new Paragraph(I18n.t("web.uninstall.entryMessage")));
        Button open = new Button(I18n.t("web.uninstall.open"), e -> WebSession.openUninstall());
        open.setEnabled(!WebSession.busy());
        v.add(open);
        return v;
    }

    /** 卸载页：填写（或从响应文件填入）要卸载的安装，预演或执行；执行时显示进度。 */
    private void renderUninstall(PageFlow f, UninstallForm form) {
        Span title = new Span(I18n.t("web.header", f.product().displayName(), f.product().version()));
        title.getStyle().set("font-weight", "600").set("font-size", "1.15em");
        HorizontalLayout header = new HorizontalLayout(title, languageSwitch(f));
        header.setWidthFull();
        header.expand(title);
        header.setAlignItems(FlexComponent.Alignment.CENTER);
        header.getStyle().set("border-bottom", "1px solid var(--vaadin-border-color, #ddd)").set("padding-bottom", "0.5em");

        VerticalLayout content = new VerticalLayout();
        content.setPadding(false);
        content.setMaxWidth("64em");
        content.add(new H2(I18n.t("web.uninstall.title")));
        PageFlow.InstallRun run = f.uninstallRun();
        boolean running = run != null && !run.finished();

        Button back = new Button(I18n.t("web.uninstall.back"), e -> WebSession.closeUninstall());
        back.addThemeVariants(ButtonVariant.TERTIARY);
        back.setEnabled(!running);
        HorizontalLayout left = new HorizontalLayout(back);
        HorizontalLayout right = new HorizontalLayout();

        if (run != null) {
            RunReport planned = run.report();
            if (planned != null && !planned.plan().isEmpty()) {
                StringBuilder sb = new StringBuilder();
                planned.plan().forEach((node, steps) -> {
                    sb.append(I18n.t("headless.planNode", node).strip()).append('\n');
                    for (int i = 0; i < steps.size(); i++) {
                        sb.append("    ").append(i + 1).append(". ").append(steps.get(i)).append('\n');
                    }
                });
                content.add(new H4(I18n.t("web.plan.title")), Dialogs.monospace(sb.toString().stripTrailing()));
            }
            content.add(runView(run, I18n.t("web.uninstall.abort"), I18n.t("web.uninstall.abortConfirm")));
            if (run.finished()) {
                RunReport r = run.report();
                if (r != null && r.dryRun() && r.exitCode() == RunReport.OK) {
                    content.add(problem(Result.info(I18n.t("web.uninstall.dryRunOk"))));
                }
                Button again = new Button(I18n.t("web.uninstall.edit"), e -> {
                    f.clearUninstall();
                    WebSession.changed();
                });
                right.add(again);
            }
        } else {
            Div msg = new Div(I18n.t("web.uninstall.message"));
            msg.getStyle().set("white-space", "pre-wrap");
            content.add(msg);
            content.add(uninstallLoad());
            content.add(uninstallFields(form));
            Button dry = new Button(I18n.t("web.uninstall.dryRun"), e -> startUninstall(f, form, true));
            Button go = new Button(I18n.t("web.uninstall.run"), e -> confirmUninstall(f, form));
            go.addThemeVariants(ButtonVariant.PRIMARY, ButtonVariant.ERROR);
            right.add(dry, go);
        }
        Div spacer = new Div();
        HorizontalLayout footer = new HorizontalLayout(left, spacer, right);
        footer.setWidthFull();
        footer.expand(spacer);
        footer.getStyle().set("border-top", "1px solid var(--vaadin-border-color, #ddd)").set("padding-top", "0.5em")
                .set("margin-top", "1em");
        content.add(footer);
        body.add(header, content);
    }

    /** 从安装用的（或保存的）响应文件填入。 */
    private Component uninstallLoad() {
        Upload upload = new Upload(event -> {
            String text;
            try (var in = event.getInputStream()) {
                text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            List<String> errors = new ArrayList<>();
            UninstallForm loaded = UninstallForm.load(WebSession.app(), WebSession.runtime(), text, errors);
            getUI().ifPresent(ui -> ui.access(() -> {
                if (loaded == null) {
                    Dialogs.error(I18n.t("web.uninstall.loadFailed"), String.join("\n", errors));
                } else {
                    WebSession.uninstallForm(loaded);
                    Dialogs.notifyOk(I18n.t("web.load.loaded", event.getFileName()));
                }
            }));
        });
        upload.setI18n(new UploadI18N()
                .setAddFiles(new UploadI18N.AddFiles().setOne(I18n.t("web.uninstall.load")).setMany(I18n.t("web.uninstall.load")))
                .setDropFiles(new UploadI18N.DropFiles().setOne(I18n.t("web.upload.drop")).setMany(I18n.t("web.upload.drop"))));
        acceptResponseFile(upload);
        return upload;
    }

    private Component uninstallFields(UninstallForm form) {
        VerticalLayout v = new VerticalLayout();
        v.setPadding(false);
        if (form.isClusterAllowed()) {
            RadioButtonGroup<String> mode = new RadioButtonGroup<>(I18n.t("page.mode.field"));
            mode.setItems("local", "nodes");
            mode.setItemLabelGenerator(m -> I18n.t("web.uninstall.mode." + m));
            mode.setValue(form.isCluster() ? "nodes" : "local");
            mode.addValueChangeListener(e -> {
                form.cluster("nodes".equals(e.getValue()));
                WebSession.changed();
            });
            v.add(mode);
        }
        TextField dir = new TextField(I18n.t("page.target.dir"));
        dir.setValue(form.dir());
        dir.setWidth("32em");
        dir.setRequiredIndicatorVisible(true);
        dir.setHelperText(I18n.t("web.uninstall.dirHelp"));
        dir.setValueChangeMode(ValueChangeMode.EAGER);
        dir.addValueChangeListener(e -> form.dir(e.getValue()));
        v.add(dir);
        if (form.isCluster()) {
            v.add(NodeEditor.create(I18n.t("page.nodes.nodes"), I18n.t("web.uninstall.nodesHelp"), null, form.nodes(),
                    WebSession.flow(), list -> {
                        form.nodes(list);
                        WebSession.changed();
                    }));
        }
        Checkbox data = new Checkbox(I18n.t("web.uninstall.removeData"), form.removeData());
        data.addValueChangeListener(e -> form.removeData(e.getValue()));
        Div dataHelp = new Div(I18n.t("web.uninstall.removeDataHelp"));
        dataHelp.getStyle().set("color", "var(--lumo-secondary-text-color, #555)").set("font-size", "var(--lumo-font-size-s, 0.875rem)");
        v.add(data, dataHelp);
        return v;
    }

    /** 执行前确认：删除数据时要输入程序目录才能继续。 */
    private void confirmUninstall(PageFlow f, UninstallForm form) {
        if (!canStart(form)) {
            return;
        }
        String where = form.isCluster()
                ? I18n.t("web.uninstall.whereCluster", form.dir(), String.join("; ", form.nodes().stream().map(org.slackerdb.installer.Node::describe).toList()))
                : I18n.t("web.uninstall.whereLocal", form.dir());
        if (form.removeData()) {
            Dialogs.confirmByTyping(I18n.t("web.uninstall.title"), where + "\n\n" + I18n.t("web.uninstall.confirmData"),
                    form.dir().trim(), I18n.t("web.uninstall.run"), () -> startUninstall(f, form, false));
        } else {
            Dialogs.confirm(I18n.t("web.uninstall.title"), where + "\n\n" + I18n.t("web.uninstall.confirm"),
                    I18n.t("web.uninstall.run"), () -> startUninstall(f, form, false));
        }
    }

    private boolean canStart(UninstallForm form) {
        List<String> problems = form.problems();
        if (!problems.isEmpty()) {
            Dialogs.error(I18n.t("web.uninstall.title"), String.join("\n", problems));
            return false;
        }
        return true;
    }

    private void startUninstall(PageFlow f, UninstallForm form, boolean dryRun) {
        if (!canStart(form)) {
            return;
        }
        try {
            f.startUninstall(form.toSpec(WebSession.runtime()), dryRun);
        } catch (RuntimeException e) {
            Dialogs.error(I18n.t("web.uninstall.title"), PageFlow.rootMessage(e));
            return;
        }
        WebSession.changed();
    }

    // ------------------------------------------------------------------ 组件页

    private Component components(PageFlow f) {
        VerticalLayout root = new VerticalLayout();
        root.setPadding(false);
        root.setSpacing(false);
        ComponentManifest m = f.runtime().components();
        String platform = f.localOnly() ? f.localPlatform().id() : null;
        Map<String, Long> sizes = platform == null ? Map.of() : f.runtime().payload().fileSizes(platform);
        for (ComponentDef c : m.roots()) {
            if (c.isInternal()) {
                continue;
            }
            addComponent(root, f, m, c, platform, sizes, 0);
        }
        long total = m.sizeOf(f.vars().getList(ComponentsPage.COMPONENTS), sizes);
        if (total > 0) {
            root.add(new Span(I18n.t("web.components.total", Sizes.human(total))));
        }
        return root;
    }

    private void addComponent(VerticalLayout root, PageFlow f, ComponentManifest m, ComponentDef c, String platform,
                              Map<String, Long> sizes, int depth) {
        if (platform != null && !c.appliesTo(platform)) {
            return;
        }
        Component row;
        if (c.isGroup()) {
            H4 h = new H4(c.label());
            h.getStyle().set("margin", "0.5em 0 0 0");
            row = h;
        } else {
            List<String> selected = f.vars().getList(ComponentsPage.COMPONENTS);
            long size = sizes.isEmpty() ? 0 : m.sizeOfComponent(c.getId(), sizes);
            Checkbox cb = new Checkbox(c.label() + (size > 0 ? I18n.t("common.paren", Sizes.human(size)) : "")
                    + (c.isRequired() ? I18n.t("web.components.required") : ""));
            cb.setValue(selected.contains(c.getId()) || c.isRequired());
            cb.setEnabled(!c.isRequired());
            if (c.getDescription() != null) {
                cb.setTooltipText(c.getDescription());
            }
            cb.addValueChangeListener(e -> {
                if (!e.isFromClient()) {
                    return;
                }
                Set<String> sel = new LinkedHashSet<>(f.vars().getList(ComponentsPage.COMPONENTS));
                if (e.getValue()) {
                    sel.add(c.getId());
                    f.vars().set(ComponentsPage.COMPONENTS, new ArrayList<>(m.closure(sel, platform)));
                } else {
                    String blocker = m.deselectBlocker(c.getId(), sel);
                    if (blocker != null) {
                        Dialogs.notifyError(I18n.t("web.cannotCancel", blocker));
                        cb.setValue(true);
                    } else {
                        sel.remove(c.getId());
                        f.vars().set(ComponentsPage.COMPONENTS, new ArrayList<>(sel));
                    }
                }
            });
            row = cb;
        }
        Div wrap = new Div(row);
        wrap.getStyle().set("padding-left", (depth * 1.5) + "em");
        root.add(wrap);
        for (ComponentDef child : c.getChildren()) {
            addComponent(root, f, m, child, platform, sizes, depth + 1);
        }
    }

    // ------------------------------------------------------------------ 节点页

    private Component testConnection(PageFlow f) {
        Button test = new Button(I18n.t("web.nodes.test"), e -> WebSession.submit(I18n.t("web.nodes.connecting"), () -> {
            InstallerPage p = f.currentPage();
            try {
                List<Host> hosts = f.hosts();
                StringBuilder sb = new StringBuilder(I18n.t("web.nodes.allOk")).append('\n');
                for (Host h : hosts) {
                    sb.append("  ").append(I18n.t(h.canElevate() ? "web.nodes.hostRoot" : "web.nodes.hostNoRoot",
                            h.name(), h.platform(), h.user())).append('\n');
                }
                f.status(p).message(Result.info(sb.toString().strip()));
            } catch (RuntimeException ex) {
                f.status(p).message(Result.error(PageFlow.rootMessage(ex)));
            }
        }));
        test.setEnabled(!WebSession.busy());
        return test;
    }

    // ------------------------------------------------------------------ 系统检查页

    private Component checks(PageFlow f, SystemCheckPage page) {
        VerticalLayout root = new VerticalLayout();
        root.setPadding(false);
        RunReport r = page.getReport();
        Button rerun = new Button(I18n.t("web.checks.rerun"), e -> WebSession.submit(I18n.t("web.checking"), f::runChecks));
        rerun.setEnabled(!WebSession.busy());
        root.add(rerun);
        if (r == null) {
            root.add(new Paragraph(WebSession.busy() ? I18n.t("web.checking") : I18n.t("web.checks.stale")));
            return root;
        }
        for (NodeReport n : r.nodes()) {
            if (n.status() == NodeStatus.CONNECT_FAILED) {
                root.add(problem(Result.error(I18n.t("web.checks.connectFailed", n.node(), n.error()))));
            }
        }
        if (!r.validation().isEmpty()) {
            root.add(problem(Result.error(I18n.t("web.invalidSettings", r.validation().render("  ")))));
        }
        if (r.fatal() != null) {
            root.add(problem(Result.error(r.fatal())));
        }
        List<CheckOutcome> all = new ArrayList<>(r.allChecks());
        all.sort(Comparator.comparingInt(InstallerView::rank));
        long errors = all.stream().filter(CheckOutcome::blocking).count();
        long warns = all.stream().filter(o -> o.severity() == Severity.WARN && !o.result().passed() && !o.ignored()).count();
        root.add(strong(r.exitCode() == RunReport.OK
                ? I18n.t("web.checks.passed", (warns > 0 ? I18n.t("web.checks.warnings", warns) : ""))
                : I18n.t("web.checks.failed", errors)));
        Grid<CheckOutcome> grid = new Grid<>();
        grid.addThemeVariants(GridVariant.LUMO_WRAP_CELL_CONTENT);   // 说明可能很长（如全部被占用的端口），不能截断
        boolean multi = r.nodes().size() > 1;
        if (multi) {
            grid.addColumn(CheckOutcome::node).setHeader(I18n.t("page.nodes.title")).setAutoWidth(true).setFlexGrow(0);
        }
        grid.addColumn(CheckOutcome::description).setHeader(I18n.t("web.checks.item")).setAutoWidth(true).setFlexGrow(0);
        grid.addColumn(CheckOutcome::statusLabel).setHeader(I18n.t("web.col.result")).setAutoWidth(true).setFlexGrow(0);
        grid.addColumn(o -> o.result().actual()).setHeader(I18n.t("web.checks.actual")).setFlexGrow(1);
        grid.addColumn(o -> o.result().passed() || o.ignored() || o.result().hint() == null ? "" : o.result().hint())
                .setHeader(I18n.t("web.checks.hint")).setFlexGrow(1);
        grid.setItems(all);
        grid.setAllRowsVisible(true);
        root.add(grid);
        return root;
    }

    private static int rank(CheckOutcome o) {
        if (o.blocking()) {
            return 0;
        }
        if (!o.result().passed() && !o.ignored()) {
            return 1;
        }
        return 2;
    }

    // ------------------------------------------------------------------ 摘要页

    private Component summary(PageFlow f, SummaryPage page) {
        VerticalLayout root = new VerticalLayout();
        root.setPadding(false);
        Map<String, List<String>> groups = f.call(page::summary);
        groups.forEach((title, lines) -> {
            root.add(new H4(title));
            Div d = new Div(String.join("\n", lines));
            d.getStyle().set("white-space", "pre-wrap");
            root.add(d);
        });
        root.add(new H4(I18n.t("web.plan.title")));
        try {
            StringBuilder sb = new StringBuilder();
            f.planDescription().forEach((node, steps) -> {
                sb.append(I18n.t("plan.node", node)).append('\n');
                for (int i = 0; i < steps.size(); i++) {
                    sb.append("  ").append(i + 1).append(". ").append(steps.get(i)).append('\n');
                }
            });
            root.add(Dialogs.monospace(sb.toString()));
        } catch (RuntimeException e) {
            root.add(problem(Result.error(I18n.t("web.plan.failed", PageFlow.rootMessage(e)))));
        }
        return root;
    }

    // ------------------------------------------------------------------ 安装页

    private Component progress(PageFlow f) {
        VerticalLayout root = new VerticalLayout();
        root.setPadding(false);
        PageFlow.InstallRun run = f.install();
        if (run == null) {
            root.add(new Paragraph(I18n.t("web.install.preparing")));
            return root;
        }
        root.add(runView(run, I18n.t("web.install.abort"), I18n.t("web.install.abortConfirm")));
        if (run.finished()) {
            root.add(new Paragraph(I18n.t("web.install.clickNext")));
        }
        return root;
    }

    /** 一次执行（安装或卸载）的进度：各节点的步骤、日志和中止按钮。 */
    private Component runView(PageFlow.InstallRun run, String abortLabel, String abortConfirm) {
        VerticalLayout root = new VerticalLayout();
        root.setPadding(false);
        RunReport r = run.report();
        if (r != null) {
            root.add(strong(run.finished() ? I18n.t("web.install.ended", r.exitLabel()) : I18n.t("web.install.running", r.phase().label())));
            for (NodeReport n : r.nodes()) {
                ProgressBar bar = new ProgressBar(0, Math.max(1, n.stepsTotal()),
                        Math.min(n.stepsDone(), Math.max(1, n.stepsTotal())));
                bar.setWidth("16em");
                String current = n.currentStep() == null ? "" : n.currentStep();
                HorizontalLayout row = new HorizontalLayout(strong(n.node()), new Span(n.status().label()), bar,
                        new Span(n.stepsTotal() == 0 ? "" : n.stepsDone() + "/" + n.stepsTotal() + " " + current));
                row.setAlignItems(FlexComponent.Alignment.CENTER);
                root.add(row);
            }
        }
        List<String> log = run.log();
        var pre = Dialogs.monospace(String.join("\n", log.size() > 400 ? log.subList(log.size() - 400, log.size()) : log));
        pre.setWidthFull();
        pre.getStyle().set("max-height", "45vh");
        root.add(new H4(I18n.t("web.install.log")), pre);
        if (!run.finished()) {
            Button abort = new Button(run.abortRequested() ? I18n.t("web.install.aborting") : abortLabel, e -> Dialogs.confirm(abortLabel,
                    abortConfirm, I18n.t("web.install.abortButton"), run::abort));
            abort.setEnabled(!run.abortRequested());
            abort.addThemeVariants(ButtonVariant.ERROR);
            root.add(abort);
        }
        return root;
    }

    // ------------------------------------------------------------------ 完成页

    private Component finish(FinishPage page) {
        VerticalLayout root = new VerticalLayout();
        root.setPadding(false);
        RunReport r = page.getReport();
        if (r == null) {
            return root;
        }
        if (r.fatal() != null) {
            root.add(problem(Result.error(r.fatal())));
        }
        if (!r.validation().isEmpty()) {
            root.add(problem(Result.error(I18n.t("web.invalidSettings", r.validation().render("  ")))));
        }
        Grid<NodeReport> grid = new Grid<>();
        grid.addColumn(NodeReport::node).setHeader(I18n.t("page.nodes.title")).setAutoWidth(true);
        grid.addColumn(n -> n.status().label()).setHeader(I18n.t("web.col.result")).setAutoWidth(true);
        grid.addColumn(n -> n.remoteLogPath() == null ? "" : n.remoteLogPath()).setHeader(I18n.t("web.finish.nodeLog")).setFlexGrow(1);
        grid.setItems(r.nodes());
        grid.setAllRowsVisible(true);
        root.add(grid);
        for (NodeReport n : r.nodes()) {
            if (n.error() != null) {
                root.add(problem(Result.error(I18n.t("common.kv", n.node(), n.error()))));
            }
        }
        List<NodeReport> scripts = r.nodesWithPrivilegedScripts();
        if (!scripts.isEmpty()) {
            root.add(new H4(I18n.t("web.finish.rootTitle")));
            root.add(new Paragraph(I18n.t("web.finish.rootMessage")));
            for (NodeReport n : scripts) {
                boolean win = n.platform() != null && n.platform().isWindows();
                root.add(strong(I18n.t("web.finish.rootScript", n.node(), (win ? I18n.t("web.finish.runAsAdmin") : "sudo sh "), n.privilegedScriptPath())));
                root.add(Dialogs.monospace(String.join("\n", n.privilegedCommands())));
            }
        }
        for (String w : r.warnings()) {
            root.add(problem(Result.warn(w)));
        }
        HorizontalLayout links = new HorizontalLayout();
        if (page.isResponseFileChanged()) {
            PageFlow f = WebSession.flow();
            String name = f.product().id() + "-install.new.yaml";
            root.add(problem(Result.warn(I18n.t("web.finish.responseChanged"))));
            links.add(Downloads.text(name, f.responseFile(ResponseFiles.Mode.SAVE), I18n.t("web.finish.downloadResponse")));
        }
        if (r.localLog() != null && r.localLog().toFile().exists()) {
            links.add(Downloads.file(r.localLog(), I18n.t("web.finish.downloadLog")));
        }
        links.add(Downloads.text("install-report.txt", Reports.summary(r), I18n.t("web.finish.downloadReport")));
        root.add(links);
        return root;
    }
}
