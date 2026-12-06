package org.slackerdb.installer.framework.ui;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.Html;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H4;
import com.vaadin.flow.component.html.Paragraph;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.progressbar.ProgressBar;
import org.slackerdb.installer.framework.InstallerRuntime;
import org.slackerdb.installer.framework.check.CheckOutcome;
import org.slackerdb.installer.framework.check.Severity;
import org.slackerdb.installer.framework.component.ComponentDef;
import org.slackerdb.installer.framework.component.ComponentManifest;
import org.slackerdb.installer.framework.config.Sizes;
import org.slackerdb.installer.framework.engine.NodeReport;
import org.slackerdb.installer.framework.engine.NodeStatus;
import org.slackerdb.installer.framework.engine.PlanContext;
import org.slackerdb.installer.framework.engine.RunOptions;
import org.slackerdb.installer.framework.engine.RunReport;
import org.slackerdb.installer.framework.response.ActionSpec;
import org.slackerdb.installer.framework.response.DeploymentSpec;
import org.slackerdb.installer.framework.response.Mode;
import org.slackerdb.installer.framework.response.ResponseFileWriter;
import org.slackerdb.installer.framework.response.SshSpec;
import org.slackerdb.installer.framework.response.ValidationErrors;
import org.slackerdb.installer.framework.target.Platform;
import org.slackerdb.installer.framework.target.Platforms;
import org.slackerdb.installer.framework.target.Target;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 通用向导页（F-WEB-06）：部署方式、节点、组件、安装目录、部署信息，以及框架自动追加的环境检查与摘要。
 */
public final class StandardPages {

    static final String CHECK_REPORT = "checks.report";
    static final String CHECK_SIGNATURE = "checks.signature";

    private StandardPages() {
    }

    /** 当前模型的“指纹”：检查结果只对这份配置有效。 */
    static String signature(ActionSpec spec) {
        return ResponseFileWriter.write(spec, ResponseFileWriter.Mode.PREVIEW, null);
    }

    // ------------------------------------------------------------------ 部署方式

    public static WizardPage deploymentMode() {
        return new WizardPage() {
            @Override
            public String title() {
                return "部署方式";
            }

            @Override
            public List<String> paths() {
                return List.of("deployment.mode", "deployment.platform");
            }

            @Override
            public Component build(PageContext ctx) {
                DeploymentSpec d = ctx.deployment();
                if (d.getMode() == null) {
                    d.setMode(Mode.LOCAL);
                }
                PageForm form = ctx.form();
                Map<String, String> modes = new LinkedHashMap<>();
                modes.put("LOCAL", "本机：安装到运行安装程序的这台机器");
                modes.put("CLUSTER", "集群：通过 SSH 安装到多台 Linux 节点");
                form.radio("deployment.mode", "部署方式", modes, true);
                InstallerRuntime rt = ctx.runtime();
                List<String> available = rt.payload().availablePlatforms();
                if (d.isLocal()) {
                    Platform local = Platform.local();
                    d.setPlatform(local.id());
                    ctx.clearErrors("deployment.platform");
                    Span s = new Span("本机平台：" + local.id());
                    form.add(s);
                    if (rt.payload().packageHome().isPresent() && !available.contains(local.id())) {
                        form.add(warning("本安装包不包含 " + local.id() + " 的程序文件（包含：" + available
                                + "），无法在本机安装。"));
                    }
                } else {
                    List<String> linux = new ArrayList<>();
                    for (Platform p : Platforms.all()) {
                        if (p.isLinux() && (available.isEmpty() || available.contains(p.id()))) {
                            linux.add(p.id());
                        }
                    }
                    if (d.getPlatform() != null && !linux.contains(d.getPlatform())) {
                        d.setPlatform(null);
                    }
                    if (d.getPlatform() == null && linux.size() == 1) {
                        d.setPlatform(linux.getFirst());
                        ctx.clearErrors("deployment.platform");
                    }
                    Map<String, String> opts = new LinkedHashMap<>();
                    linux.forEach(p -> opts.put(p, p));
                    form.select("deployment.platform", "节点平台（所有节点必须相同）", opts);
                }
                return form.component();
            }
        };
    }

    // ------------------------------------------------------------------ 节点

    public static WizardPage nodes() {
        return new WizardPage() {
            @Override
            public String title() {
                return "节点";
            }

            @Override
            public List<String> paths() {
                return List.of("deployment.ssh", "deployment.nodes", "deployment.roles");
            }

            @Override
            public Component build(PageContext ctx) {
                DeploymentSpec d = ctx.deployment();
                if (d.getSsh() == null) {
                    d.setSsh(new SshSpec());
                }
                PageForm form = ctx.form();
                form.add(new Paragraph("安装程序使用 SSH 密钥登录各节点（不支持密码，不校验主机指纹）。"
                        + "请先确认密钥可以免密登录全部节点。"));
                form.text("deployment.ssh.user", "SSH 用户");
                form.port("deployment.ssh.port", "SSH 端口");
                form.path("deployment.ssh.privateKey", "私钥文件（安装程序所在机器上的路径，留空用 ~/.ssh 默认密钥）");
                form.hosts("deployment.nodes", "节点");
                Grid<NodeProbe> grid = new Grid<>();
                grid.addColumn(NodeProbe::node).setHeader("节点").setAutoWidth(true);
                grid.addColumn(NodeProbe::result).setHeader("结果").setFlexGrow(1);
                grid.setAllRowsVisible(true);
                grid.setVisible(false);
                Button test = new Button("测试连接");
                test.addClickListener(e -> {
                    List<String> nodes = d.targetNodes();
                    if (nodes.isEmpty()) {
                        Dialogs.notifyError("请先填写节点");
                        return;
                    }
                    test.setEnabled(false);
                    test.setText("正在连接…");
                    ctx.async(() -> probe(ctx.runtime(), d, nodes), rows -> {
                        grid.setItems(rows);
                        grid.setVisible(true);
                        test.setEnabled(true);
                        test.setText("测试连接");
                    }, ex -> {
                        test.setEnabled(true);
                        test.setText("测试连接");
                        Dialogs.notifyError("测试失败：" + ex.getMessage());
                    });
                });
                form.add(test, grid);
                return form.component();
            }
        };
    }

    record NodeProbe(String node, String result) {
    }

    static List<NodeProbe> probe(InstallerRuntime rt, DeploymentSpec d, List<String> nodes) {
        List<NodeProbe> rows = new ArrayList<>();
        nodes.parallelStream().map(n -> {
            try (Target t = rt.connector().connect(n, d)) {
                String r = "已连接：" + t.platform().id() + "，" + t.privilege().label();
                if (d.getPlatform() != null && !d.getPlatform().equals(t.platform().id())) {
                    r += "（与所选平台 " + d.getPlatform() + " 不符）";
                }
                return new NodeProbe(n, r);
            } catch (RuntimeException ex) {
                return new NodeProbe(n, "失败：" + ex.getMessage());
            }
        }).forEachOrdered(rows::add);
        return rows;
    }

    // ------------------------------------------------------------------ 组件

    public static WizardPage components() {
        return new WizardPage() {
            @Override
            public String title() {
                return "组件";
            }

            @Override
            public List<String> paths() {
                return List.of("deployment.components");
            }

            @Override
            public Component build(PageContext ctx) {
                VerticalLayout root = new VerticalLayout();
                root.setPadding(false);
                ComponentManifest m = ctx.runtime().components();
                DeploymentSpec d = ctx.deployment();
                if (m.isEmpty()) {
                    root.add(new Paragraph("本安装包没有可选组件。"));
                    return root;
                }
                String platform = d.getPlatform();
                Map<String, Long> sizes = platform == null ? Map.of() : ctx.runtime().payload().fileSizes(platform);
                if (d.getComponents() == null || d.getComponents().isEmpty()) {
                    List<String> all = new ArrayList<>();
                    for (ComponentDef c : m.components()) {
                        if (!c.isGroup() && (platform == null || c.appliesTo(platform))) {
                            all.add(c.getId());
                        }
                    }
                    d.setComponents(new ArrayList<>(m.closure(all, platform)));
                }
                for (ComponentDef c : m.roots()) {
                    addComponent(root, ctx, m, c, platform, sizes, 0);
                }
                long total = m.sizeOf(d.getComponents(), sizes);
                if (total > 0) {
                    root.add(new Span("合计约 " + Sizes.human(total)));
                }
                if (!ctx.errors().isEmpty()) {
                    ctx.errors().all().forEach(e -> root.add(warning(e.message())));
                }
                return root;
            }
        };
    }

    private static void addComponent(VerticalLayout root, PageContext ctx, ComponentManifest m, ComponentDef c,
                                     String platform, Map<String, Long> sizes, int depth) {
        if (platform != null && !c.appliesTo(platform)) {
            return;
        }
        DeploymentSpec d = ctx.deployment();
        Component row;
        if (c.isGroup()) {
            H4 h = new H4(c.label());
            h.getStyle().set("margin", "0.5em 0 0 0");
            row = h;
        } else {
            long size = sizes.isEmpty() ? 0 : m.sizeOfComponent(c.getId(), sizes);
            Checkbox cb = new Checkbox(c.label() + (size > 0 ? "（" + Sizes.human(size) + "）" : "")
                    + (c.isRequired() ? "（必选）" : ""));
            cb.setValue(d.getComponents().contains(c.getId()));
            cb.setEnabled(!c.isRequired());
            if (c.getDescription() != null) {
                cb.setTooltipText(c.getDescription());
            }
            cb.addValueChangeListener(e -> {
                if (!e.isFromClient()) {
                    return;
                }
                Set<String> sel = new LinkedHashSet<>(d.getComponents());
                if (e.getValue()) {
                    sel.add(c.getId());
                    d.setComponents(new ArrayList<>(m.closure(sel, platform)));
                } else {
                    String blocker = m.deselectBlocker(c.getId(), sel);
                    if (blocker != null) {
                        Dialogs.notifyError("不能取消：" + blocker);
                    } else {
                        sel.remove(c.getId());
                        d.setComponents(new ArrayList<>(sel));
                    }
                }
                ctx.refresh();
            });
            row = cb;
        }
        Div wrap = new Div(row);
        wrap.getStyle().set("padding-left", (depth * 1.5) + "em");
        root.add(wrap);
        for (ComponentDef child : c.getChildren()) {
            addComponent(root, ctx, m, child, platform, sizes, depth + 1);
        }
    }

    // ------------------------------------------------------------------ 安装目录

    public static WizardPage installDir() {
        return new WizardPage() {
            @Override
            public String title() {
                return "安装目录";
            }

            @Override
            public List<String> paths() {
                return List.of("deployment.installDir");
            }

            @Override
            public Component build(PageContext ctx) {
                PageForm form = ctx.form();
                var f = form.path("deployment.installDir", "安装目录（节点上的绝对路径）");
                String id = ctx.runtime().product().id();
                f.setPlaceholder(Platform.WINDOWS_X64.id().equals(ctx.deployment().getPlatform())
                        ? "C:\\" + id : "/opt/" + id);
                long size = new PlanContext(ctx.runtime(), ctx.spec()).payloadSize();
                form.add(new Paragraph("目录不存在会新建；已存在时必须为空，或是本程序以前的安装（会覆盖程序文件，保留数据）。"
                        + (size > 0 ? "程序文件约 " + Sizes.human(size) + "。" : "")));
                return form.component();
            }
        };
    }

    // ------------------------------------------------------------------ 部署信息（管理类动作）

    /** 管理类动作（加节点、建库）用：只读显示响应文件中的部署信息，必须与安装时一致。 */
    public static WizardPage deploymentInfo() {
        return new WizardPage() {
            @Override
            public String title() {
                return "部署信息";
            }

            @Override
            public List<String> paths() {
                return List.of("deployment");
            }

            @Override
            public Component build(PageContext ctx) {
                VerticalLayout root = new VerticalLayout();
                root.setPadding(false);
                DeploymentSpec d = ctx.deployment();
                root.add(new Paragraph("以下信息来自加载的响应文件，必须与当前部署一致（请使用安装时或上次变更后生成的响应文件）。"));
                root.add(kv("部署方式", d.getMode() == null ? "（缺）" : (d.isLocal() ? "本机" : "集群")));
                root.add(kv("平台", d.getPlatform()));
                root.add(kv("安装目录", d.getInstallDir()));
                if (d.isCluster()) {
                    root.add(kv("SSH", d.getSsh() == null ? "（缺）" : d.getSsh().getUser() + "@:" + d.getSsh().getPort()));
                    root.add(kv("节点", String.join(", ", d.targetNodes())));
                }
                root.add(kv("组件", d.getComponents() == null ? "" : String.join(", ", d.getComponents())));
                if (!ctx.errors().isEmpty()) {
                    root.add(warning("部署信息不完整或有误，请回到首页加载正确的响应文件：\n" + ctx.errors().render("  ")));
                }
                return root;
            }
        };
    }

    // ------------------------------------------------------------------ 环境检查（自动追加）

    static WizardPage checks() {
        return new WizardPage() {
            @Override
            public String title() {
                return "环境检查";
            }

            @Override
            public Component build(PageContext ctx) {
                VerticalLayout root = new VerticalLayout();
                root.setPadding(false);
                Span status = new Span();
                ProgressBar bar = new ProgressBar();
                bar.setIndeterminate(true);
                bar.setVisible(false);
                Grid<CheckOutcome> grid = new Grid<>();
                grid.addColumn(CheckOutcome::node).setHeader("节点").setAutoWidth(true);
                grid.addColumn(CheckOutcome::description).setHeader("检查项").setAutoWidth(true);
                grid.addColumn(CheckOutcome::statusLabel).setHeader("结果").setAutoWidth(true);
                grid.addColumn(o -> o.result().actual()).setHeader("实际情况").setFlexGrow(1);
                grid.addColumn(o -> o.result().passed() || o.ignored() ? "" : nz(o.result().hint()))
                        .setHeader("处理建议").setFlexGrow(1);
                grid.setAllRowsVisible(true);
                Div connErrors = new Div();
                Button rerun = new Button("重新检查");
                root.add(new Paragraph("连接全部节点并执行安装前检查，不做任何改动。ERROR 必须解决；WARN 可以继续，"
                        + "也可以在响应文件 checks.override 中豁免。"), new HorizontalLayout(rerun, status), bar,
                        connErrors, grid);
                Runnable show = () -> {
                    RunReport r = (RunReport) ctx.attributes().get(CHECK_REPORT);
                    if (r == null) {
                        return;
                    }
                    List<CheckOutcome> all = new ArrayList<>(r.allChecks());
                    all.sort(Comparator.comparingInt(StandardPages::rank));
                    grid.setItems(all);
                    connErrors.removeAll();
                    for (NodeReport n : r.nodes()) {
                        if (n.status() == NodeStatus.CONNECT_FAILED) {
                            connErrors.add(warning(n.node() + " 连接失败：" + n.error()));
                        }
                    }
                    if (!r.validation().isEmpty()) {
                        connErrors.add(warning("响应文件有误：\n" + r.validation().render("  ")));
                    }
                    if (r.fatal() != null) {
                        connErrors.add(warning(r.fatal()));
                    }
                    long warn = all.stream().filter(o -> o.severity() == Severity.WARN && !o.result().passed() && !o.ignored())
                            .count();
                    status.setText(r.exitCode() == RunReport.OK
                            ? "检查通过" + (warn > 0 ? "（" + warn + " 项警告）" : "")
                            : "检查未通过，请处理后重新检查");
                };
                Runnable run = () -> {
                    rerun.setEnabled(false);
                    bar.setVisible(true);
                    status.setText("正在检查…");
                    String sig = signature(ctx.spec());
                    ctx.async(() -> ctx.runtime().engine().run(ctx.action(), ctx.spec(),
                            RunOptions.builder().dryRun(true).build()), r -> {
                        ctx.attributes().put(CHECK_REPORT, r);
                        ctx.attributes().put(CHECK_SIGNATURE, sig);
                        bar.setVisible(false);
                        rerun.setEnabled(true);
                        show.run();
                    }, ex -> {
                        bar.setVisible(false);
                        rerun.setEnabled(true);
                        status.setText("检查出错：" + ex.getMessage());
                    });
                };
                rerun.addClickListener(e -> run.run());
                if (signature(ctx.spec()).equals(ctx.attributes().get(CHECK_SIGNATURE))) {
                    show.run();
                } else {
                    run.run();
                }
                return root;
            }

            @Override
            public String blockNext(PageContext ctx) {
                RunReport r = (RunReport) ctx.attributes().get(CHECK_REPORT);
                if (r == null || !r.finished()) {
                    return "请等待检查完成";
                }
                if (!signature(ctx.spec()).equals(ctx.attributes().get(CHECK_SIGNATURE))) {
                    return "配置已改变，请重新检查";
                }
                return r.exitCode() == RunReport.OK ? null : "检查未通过，请处理后点“重新检查”";
            }
        };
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

    // ------------------------------------------------------------------ 摘要（自动追加）

    static WizardPage summary() {
        return new WizardPage() {
            @Override
            public String title() {
                return "摘要";
            }

            @Override
            public String nextLabel() {
                return "开始执行";
            }

            @Override
            public Component build(PageContext ctx) {
                VerticalLayout root = new VerticalLayout();
                root.setPadding(false);
                ValidationErrors errors = ctx.runtime().loader().validate(ctx.action(), ctx.spec(), true);
                if (!errors.isEmpty()) {
                    root.add(warning("还有问题需要处理：\n" + errors.render("  ")));
                }
                root.add(new H4("执行计划"));
                try {
                    PlanContext pctx = new PlanContext(ctx.runtime(), ctx.spec());
                    if (errors.isEmpty()) {
                        Map<String, List<String>> plan = ctx.runtime().engine().plan(ctx.action(), ctx.spec())
                                .describe(pctx);
                        StringBuilder sb = new StringBuilder();
                        plan.forEach((node, steps) -> {
                            sb.append("节点 ").append(node).append('\n');
                            for (int i = 0; i < steps.size(); i++) {
                                sb.append("  ").append(i + 1).append(". ").append(steps.get(i)).append('\n');
                            }
                        });
                        root.add(Dialogs.monospace(sb.toString()));
                    }
                } catch (RuntimeException e) {
                    root.add(warning("生成计划失败：" + e.getMessage()));
                }
                root.add(new H4("响应文件"));
                root.add(new Paragraph("保存的文件不含敏感值明文；以后在终端执行（install.sh -f）或加载到向导前请补上。"));
                root.add(Dialogs.monospace(ResponseFileWriter.write(ctx.spec(), ResponseFileWriter.Mode.PREVIEW, null)));
                return root;
            }
        };
    }

    // ------------------------------------------------------------------ 工具

    static Component warning(String text) {
        Div d = new Div(text);
        d.getStyle().set("white-space", "pre-wrap").set("color", "var(--lumo-error-text-color, #c62828)");
        return d;
    }

    static Component kv(String k, String v) {
        return new Html("<div><b>" + escape(k) + "：</b>" + escape(nz(v)) + "</div>");
    }

    static String nz(String s) {
        return s == null ? "" : s;
    }

    static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
