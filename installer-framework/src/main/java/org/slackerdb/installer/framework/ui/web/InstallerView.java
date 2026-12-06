package org.slackerdb.installer.framework.ui.web;

import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.DetachEvent;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.H4;
import com.vaadin.flow.component.html.Paragraph;
import com.vaadin.flow.component.html.Pre;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.progressbar.ProgressBar;
import com.vaadin.flow.component.upload.Upload;
import com.vaadin.flow.router.HasDynamicTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.shared.Registration;
import org.slackerdb.installer.framework.InstallerRuntime;
import org.slackerdb.installer.framework.cli.Reports;
import org.slackerdb.installer.framework.engine.Action;
import org.slackerdb.installer.framework.engine.NodeReport;
import org.slackerdb.installer.framework.engine.NodeStatus;
import org.slackerdb.installer.framework.engine.RunReport;
import org.slackerdb.installer.framework.response.FieldError;
import org.slackerdb.installer.framework.response.LoadResult;
import org.slackerdb.installer.framework.response.ResponseFileWriter;
import org.slackerdb.installer.framework.response.SpecValidator;
import org.slackerdb.installer.framework.response.ValidationErrors;
import org.slackerdb.installer.framework.ui.Dialogs;
import org.slackerdb.installer.framework.ui.Downloads;
import org.slackerdb.installer.framework.ui.PageContext;
import org.slackerdb.installer.framework.ui.WizardPage;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 唯一的路由：根据状态显示 首页 / 向导 / 执行中 / 完成（F-WEB-02）。
 */
@Route("")
public class InstallerView extends VerticalLayout implements HasDynamicTitle {

    private final WebState state = WebState.get();
    private final InstallerRuntime runtime = state.runtime();
    private final Div body = new Div();
    private Registration hubRegistration;

    public InstallerView() {
        setSizeFull();
        setPadding(true);
        Span title = new Span(runtime.product().displayName() + " " + runtime.product().version() + " 安装程序");
        title.getStyle().set("font-weight", "600").set("font-size", "1.2em");
        add(title, body);
        body.setWidthFull();
        render();
    }

    @Override
    public String getPageTitle() {
        return runtime.product().displayName() + " 安装程序";
    }

    @Override
    protected void onAttach(AttachEvent event) {
        UI ui = event.getUI();
        hubRegistration = state.hub().subscribe(() -> ui.access(this::onProgress));
    }

    @Override
    protected void onDetach(DetachEvent event) {
        if (hubRegistration != null) {
            hubRegistration.remove();
        }
    }

    private void onProgress() {
        if (state.hub().showingResult()) {
            render();
        }
    }

    void render() {
        body.removeAll();
        if (state.hub().showingResult()) {
            RunReport r = state.hub().report();
            body.add(state.hub().running() || r == null || !r.finished() ? execution() : done(r));
        } else if (state.inWizard()) {
            body.add(wizard());
        } else {
            body.add(home());
        }
    }

    // ================================================================== 首页

    private Component home() {
        VerticalLayout root = new VerticalLayout();
        root.setPadding(false);
        root.add(new Paragraph("请选择要执行的操作，或加载一个响应文件（可以不完整，缺少的内容在向导中补填）。"));
        Map<String, List<Action<?>>> groups = new LinkedHashMap<>();
        for (Action<?> a : runtime.registry().actions()) {
            groups.computeIfAbsent(a.info().group() == null ? "操作" : a.info().group(), k -> new ArrayList<>()).add(a);
        }
        groups.forEach((g, list) -> {
            root.add(new H3(g));
            for (Action<?> a : list) {
                Button start = new Button("开始", e -> {
                    state.begin(a);
                    render();
                });
                VerticalLayout text = new VerticalLayout(strong(a.info().displayName()),
                        new Span(a.info().description() == null ? "" : a.info().description()));
                text.setPadding(false);
                text.setSpacing(false);
                HorizontalLayout row = new HorizontalLayout(text, start);
                row.setAlignItems(FlexComponent.Alignment.CENTER);
                row.setWidthFull();
                row.expand(text);
                row.getStyle().set("border", "1px solid var(--vaadin-border-color, #ddd)").set("border-radius", "6px")
                        .set("padding", "0.5em 1em").set("max-width", "48em");
                root.add(row);
            }
        });
        root.add(new H3("加载响应文件"));
        Upload upload = new Upload(event -> {
            String text;
            try (var in = event.getInputStream()) {
                text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            String name = event.getFileName();
            event.getUI().access(() -> loaded(runtime.loader().load(text), name));
        });
        upload.setAcceptedFileTypes(".yaml", ".yml", "application/x-yaml", "text/yaml");
        upload.setMaxFiles(1);
        root.add(upload);
        Button quit = new Button("退出安装程序", e -> Dialogs.confirm("退出安装程序",
                "结束安装程序进程。浏览器页面将无法继续使用。", "退出", () -> {
                    Thread t = new Thread(() -> {
                        try {
                            Thread.sleep(500);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                        System.exit(0);
                    });
                    t.start();
                    body.removeAll();
                    body.add(new Paragraph("安装程序已退出，可以关闭此页面。"));
                }));
        quit.addThemeVariants(ButtonVariant.TERTIARY);
        root.add(quit);
        return root;
    }

    private void loaded(LoadResult r, String fileName) {
        if (!r.canLoadInWeb()) {
            Dialogs.error("无法加载 " + fileName, "响应文件格式有误：\n" + render(r.format()));
            return;
        }
        state.begin(r, fileName);
        List<WizardPage> pages = state.wizard().visiblePages(state.spec());
        state.unlockAllPages(pages.size());
        List<FieldError> missing = r.missing();
        int target = pages.size() - 1;
        for (FieldError e : missing) {
            int p = state.wizard().pageOwning(state.spec(), e.path());
            if (p >= 0) {
                target = Math.min(target, p);
            }
        }
        state.pageIndex(missing.isEmpty() ? pages.size() - 1 : target);
        if (!missing.isEmpty()) {
            state.attributes().put("pending.errors", pageErrors(pages.get(state.pageIndex()), r.problems()));
        }
        StringBuilder msg = new StringBuilder("已带入 " + r.filledCount() + " 项。");
        if (!missing.isEmpty()) {
            msg.append("\n还需要填写 ").append(missing.size()).append(" 项（敏感值不会保存在文件里，需要重新填写）：\n")
                    .append(render(missing));
        }
        if (!r.unknown().isEmpty()) {
            msg.append("\n以下字段不认识，已忽略：\n").append(render(r.unknown()));
        }
        if (!r.business().isEmpty()) {
            msg.append("\n以下内容不符合规则，请修改：\n").append(render(r.business()));
        }
        render();
        Dialogs.error("已加载 " + fileName, msg.toString());
    }

    private static String render(List<FieldError> errors) {
        StringBuilder sb = new StringBuilder();
        for (FieldError e : errors) {
            sb.append("  ").append(e.path().isEmpty() ? "" : e.path() + "：").append(e.message()).append('\n');
        }
        return sb.toString();
    }

    // ================================================================== 向导

    private Component wizard() {
        List<WizardPage> pages = state.wizard().visiblePages(state.spec());
        int index = Math.min(state.pageIndex(), pages.size() - 1);
        WizardPage page = pages.get(index);
        PageContext ctx = new PageContext(runtime, state.action(), state.spec(), state.attributes(), this::render);
        Object pending = state.attributes().remove("pending.errors");
        if (pending instanceof ValidationErrors ve) {
            ctx.errors(ve);
        }

        VerticalLayout nav = new VerticalLayout();
        nav.setPadding(false);
        nav.setSpacing(false);
        nav.setWidth("12em");
        for (int i = 0; i < pages.size(); i++) {
            int target = i;
            Button b = new Button((i + 1) + ". " + pages.get(i).title(), e -> {
                state.pageIndex(target);
                render();
            });
            b.addThemeVariants(ButtonVariant.TERTIARY);
            b.setEnabled(i <= state.furthestPage() && i != index);
            if (i == index) {
                b.getStyle().set("font-weight", "700");
            }
            nav.add(b);
        }

        VerticalLayout content = new VerticalLayout();
        content.setPadding(false);
        String heading = state.action().info().displayName() + " · " + page.title();
        content.add(new H2(heading));
        if (state.sourceName() != null) {
            content.add(new Span("响应文件：" + state.sourceName()));
        }
        Component built;
        try {
            built = page.build(ctx);
        } catch (RuntimeException e) {
            built = new Paragraph("本页加载失败：" + e.getMessage());
        }
        content.add(built);

        Button home = new Button("返回首页", e -> Dialogs.confirm("返回首页",
                "当前填写的内容将丢失。需要的话请先“保存响应文件”。", "返回首页", () -> {
                    state.reset();
                    render();
                }));
        home.addThemeVariants(ButtonVariant.TERTIARY);
        Button save = new Button("保存响应文件", e -> saveDialog());
        Button back = new Button("上一步", e -> {
            state.pageIndex(index - 1);
            render();
        });
        back.setEnabled(index > 0);
        Button next = new Button(page.nextLabel(), e -> next(pages, index, ctx));
        next.addThemeVariants(ButtonVariant.PRIMARY);
        Div spacer = new Div();
        HorizontalLayout footer = new HorizontalLayout(home, save, spacer, back, next);
        footer.setWidthFull();
        footer.setMaxWidth("60em");
        footer.expand(spacer);
        content.add(footer);

        HorizontalLayout root = new HorizontalLayout(nav, content);
        root.setWidthFull();
        root.expand(content);
        return root;
    }

    private static ValidationErrors pageErrors(WizardPage page, ValidationErrors all) {
        ValidationErrors out = new ValidationErrors();
        for (FieldError e : all.all()) {
            if (page.owns(e.path()) && e.kind() != FieldError.Kind.UNKNOWN) {
                out.add(e.path(), e.message(), e.kind());
            }
        }
        return out;
    }

    private void next(List<WizardPage> pages, int index, PageContext ctx) {
        WizardPage page = pages.get(index);
        ValidationErrors errors = pageErrors(page, runtime.loader().validate(state.action(), state.spec(), false));
        try {
            page.validate(ctx, errors);
        } catch (RuntimeException e) {
            errors.add("", e.getMessage());
        }
        if (!errors.isEmpty()) {
            state.attributes().put("pending.errors", errors);
            render();
            Dialogs.notifyError("请先处理本页标出的问题");
            return;
        }
        String block = page.blockNext(ctx);
        if (block != null) {
            Dialogs.notifyError(block);
            return;
        }
        if (index < pages.size() - 1) {
            state.pageIndex(index + 1);
            render();
            return;
        }
        // 最后一页：完整校验后执行
        ValidationErrors all = runtime.loader().validate(state.action(), state.spec(), true);
        if (!all.isEmpty()) {
            FieldError first = all.all().getFirst();
            int p = state.wizard().pageOwning(state.spec(), first.path());
            if (p >= 0 && p != index) {
                state.pageIndex(p);
                state.attributes().put("pending.errors", pageErrors(pages.get(p), all));
            }
            render();
            Dialogs.notifyError("还有问题需要处理：" + first.path() + " " + first.message());
            return;
        }
        Dialogs.confirm("开始执行", "将按摘要中的计划修改目标节点。执行中失败的节点会自动回滚本次新建的内容（数据目录不会被删除）。",
                "开始执行", () -> {
                    if (!state.hub().start(runtime, state.action(), state.spec())) {
                        Dialogs.notifyError("已有执行在进行中");
                    }
                    render();
                });
    }

    private void saveDialog() {
        int missing = SpecValidator.missing(state.spec()).size();
        String yaml = ResponseFileWriter.write(state.spec(), ResponseFileWriter.Mode.SAVE,
                ResponseFileWriter.standardHeader(runtime.product().displayName(), missing));
        String name = state.sourceName() != null ? state.sourceName() : state.action().name() + ".yaml";
        Dialogs.info("保存响应文件",
                new Paragraph(missing > 0 ? "当前内容还不完整（缺少 " + missing + " 项），保存后只能在向导中加载继续填写。"
                        : "可以用 install.sh -f <文件> 在终端执行，或以后在向导中加载。"),
                new Paragraph("敏感值（密码等）不会写入文件：使用前请补上明文，或写成 ${env:变量名}。"),
                Downloads.text(name, yaml, "下载 " + name),
                Dialogs.monospace(yaml));
    }

    // ================================================================== 执行中

    private Component execution() {
        VerticalLayout root = new VerticalLayout();
        root.setPadding(false);
        RunReport r = state.hub().report();
        Action<?> a = state.hub().action();
        root.add(new H2((a == null ? "" : a.info().displayName()) + " · 正在执行"
                + (r == null ? "" : "（" + r.phase().label() + "）")));
        if (r != null) {
            for (NodeReport n : r.nodes()) {
                root.add(nodeCard(n));
            }
        }
        Pre log = Dialogs.monospace(String.join("\n", tail(state.hub().log(), 300)));
        log.setWidthFull();
        log.getStyle().set("max-height", "40vh");
        root.add(new H4("日志"), log);
        Button abort = new Button(state.hub().abortRequested() ? "正在中止…" : "中止", e -> Dialogs.confirm("中止执行",
                "当前步骤完成后停止，未完成的节点会回滚本次新建的内容。已完成的节点保持不变。", "中止", () -> {
                    state.hub().abort();
                    render();
                }));
        abort.setEnabled(!state.hub().abortRequested());
        abort.addThemeVariants(ButtonVariant.ERROR);
        root.add(abort);
        return root;
    }

    private Component nodeCard(NodeReport n) {
        ProgressBar bar = new ProgressBar(0, Math.max(1, n.stepsTotal()), Math.min(n.stepsDone(), Math.max(1, n.stepsTotal())));
        bar.setWidth("20em");
        String current = n.currentStep() == null ? "" : n.currentStep();
        HorizontalLayout row = new HorizontalLayout(strong(n.node()), new Span(n.status().label()), bar,
                new Span(n.stepsTotal() == 0 ? "" : n.stepsDone() + "/" + n.stepsTotal() + " " + current));
        row.setAlignItems(FlexComponent.Alignment.CENTER);
        return row;
    }

    private static List<String> tail(List<String> lines, int n) {
        return lines.size() <= n ? lines : lines.subList(lines.size() - n, lines.size());
    }

    // ================================================================== 完成

    private Component done(RunReport r) {
        VerticalLayout root = new VerticalLayout();
        root.setPadding(false);
        Action<?> a = state.hub().action();
        root.add(new H2((a == null ? "" : a.info().displayName()) + " · " + r.exitLabel()));
        if (r.fatal() != null) {
            root.add(new Paragraph(r.fatal()));
        }
        if (!r.validation().isEmpty()) {
            root.add(Dialogs.monospace("响应文件有误：\n" + r.validation().render("  ")));
        }
        Grid<NodeReport> grid = new Grid<>();
        grid.addColumn(NodeReport::node).setHeader("节点").setAutoWidth(true);
        grid.addColumn(n -> n.status().label()).setHeader("结果").setAutoWidth(true);
        grid.addColumn(n -> n.error() == null ? "" : n.error()).setHeader("说明").setFlexGrow(1);
        grid.addColumn(n -> n.remoteLogPath() == null ? "" : n.remoteLogPath()).setHeader("节点日志").setAutoWidth(true);
        grid.setItems(r.nodes());
        grid.setAllRowsVisible(true);
        root.add(grid);
        for (NodeReport n : r.nodes()) {
            if (n.error() != null) {
                root.add(Dialogs.monospace(n.node() + "：" + n.error()));
            }
        }

        List<NodeReport> scripts = r.nodesWithPrivilegedScripts();
        if (!scripts.isEmpty()) {
            root.add(new H4("需要以 root/管理员执行的操作"));
            root.add(new Paragraph("安装程序没有相应权限，以下操作已写入各节点的脚本（可以重复执行）。请登录节点执行："));
            for (NodeReport n : scripts) {
                boolean win = n.platform() != null && n.platform().isWindows();
                root.add(strong(n.node() + "：" + (win ? "以管理员身份运行 " : "sudo sh ") + n.privilegedScriptPath()));
                root.add(Dialogs.monospace(String.join("\n", n.privilegedCommands())));
            }
        }
        for (String w : r.warnings()) {
            root.add(new Paragraph("提示：" + w));
        }
        HorizontalLayout links = new HorizontalLayout();
        if (r.updatedSpecFile() != null) {
            links.add(Downloads.file(r.updatedSpecFile(), "下载更新后的响应文件（以后加减节点、管理数据库请使用它）"));
        }
        if (r.localLog() != null && r.localLog().toFile().exists()) {
            links.add(Downloads.file(r.localLog(), "下载安装日志"));
        }
        links.add(Downloads.text("report.txt", Reports.summary(r), "下载报告"));
        root.add(links);

        Button home = new Button("返回首页", e -> {
            state.hub().acknowledge();
            state.reset();
            render();
        });
        home.addThemeVariants(ButtonVariant.PRIMARY);
        HorizontalLayout footer = new HorizontalLayout(home);
        boolean failed = r.nodes().stream().anyMatch(n -> n.status() != NodeStatus.SUCCEEDED);
        if (failed && state.inWizard()) {
            Button back = new Button("返回向导修改", e -> {
                state.hub().acknowledge();
                state.attributes().remove("checks.signature");
                render();
            });
            footer.add(back);
        }
        root.add(footer);
        return root;
    }

    private static Component strong(String text) {
        Span s = new Span(text);
        s.getStyle().set("font-weight", "600");
        return s;
    }
}
