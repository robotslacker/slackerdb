package org.slackerdb.installer.internal.flow;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.Field;
import org.slackerdb.installer.FinishPage;
import org.slackerdb.installer.InstallPage;
import org.slackerdb.installer.InstallerApp;
import org.slackerdb.installer.InstallerPage;
import org.slackerdb.installer.Result;
import org.slackerdb.installer.SummaryPage;
import org.slackerdb.installer.internal.InstallerRuntime;
import org.slackerdb.installer.internal.cli.ConsoleListener;
import org.slackerdb.installer.internal.engine.RunReport;
import org.slackerdb.installer.internal.response.FieldError;
import org.slackerdb.installer.internal.response.ValidationErrors;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 终端安装（{@code install.sh -f 响应文件}）：不显示界面，按页面顺序“虚拟地”走一遍——
 * 每页做与 Web 相同的校验与回调（字段 → validate → 默认页检查 → onNext），一次性列出所有问题；
 * 全部通过后执行安装。
 */
public final class HeadlessRunner {

    private final InstallerApp app;
    private final InstallerRuntime runtime;
    private final PrintStream out;
    private PageFlow lastFlow;
    private String updatedResponse;

    public HeadlessRunner(InstallerApp app, InstallerRuntime runtime, PrintStream out) {
        this.app = app;
        this.runtime = runtime;
        this.out = out;
    }

    /** 终端交互：确认问题按 {@code --yes} 回答，消息直接打印。 */
    public static Interaction interaction(boolean yes, PrintStream out) {
        return new Interaction() {
            @Override
            public boolean confirm(String message) {
                out.println((yes ? I18n.t("headless.autoYes") : I18n.t("headless.autoNo")) + message.replace("\n", "\n  "));
                return yes;
            }

            @Override
            public void message(InstallerPage page, Result.Level level, String message) {
                out.println("[" + page.getTitle() + "] " + (level == Result.Level.INFO ? "" : level + " ") + message);
            }
        };
    }

    /**
     * 最近一次运行后更新了的响应文件（保存模式，敏感值不写明文）；没有更新时为 null。
     * 只有产品在完成页调用了 {@code FinishPage.setResponseFileChanged()}（例如增删节点改变了部署）时才会有。
     */
    public String updatedResponse() {
        return updatedResponse;
    }

    /** 最近一次运行的流程（测试检查变量用）。 */
    public PageFlow flow() {
        return lastFlow;
    }

    public int run(Path file, boolean dryRun, boolean yes, String failAt) {
        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            out.println(I18n.t("headless.cannotRead", file, e.getMessage()));
            return RunReport.NOT_STARTED;
        }
        int code = runText(text, dryRun, yes, failAt);
        if (updatedResponse != null) {
            String name = file.getFileName().toString().replaceFirst("\\.(ya?ml)$", "");
            Path target = file.toAbsolutePath().resolveSibling(name + ".new.yaml");
            try {
                Files.writeString(target, updatedResponse, StandardCharsets.UTF_8);
                out.println(I18n.t("headless.updatedResponse", target));
            } catch (IOException e) {
                out.println(I18n.t("headless.updatedResponseFailed", target, e.getMessage()));
            }
        }
        return code;
    }

    public int runText(String text, boolean dryRun, boolean yes, String failAt) {
        PageFlow flow = new PageFlow(app, runtime, interaction(yes, out), true);
        lastFlow = flow;
        updatedResponse = null;
        try {
            flow.start();
            ValidationErrors loadErrors = ResponseFiles.load(text, flow.vars(), runtime.product());
            if (!loadErrors.isEmpty()) {
                out.println(I18n.t("headless.invalidResponse"));
                out.print(loadErrors.render("  "));
                return RunReport.NOT_STARTED;
            }
            List<String> problems = validatePages(flow);
            if (!problems.isEmpty()) {
                out.println(I18n.t("headless.cannotRun"));
                problems.forEach(p -> out.println("  " + p.replace("\n", "\n    ")));
                return RunReport.NOT_STARTED;
            }
            int nodes;
            try {
                nodes = flow.spec().getDeployment().targetNodes().size();
            } catch (RuntimeException e) {
                out.println(I18n.t("headless.cannotRun"));
                out.println("  " + PageFlow.rootMessage(e));
                return RunReport.NOT_STARTED;
            }
            printPlan(flow);
            PageFlow.InstallRun run = flow.startInstall(dryRun, failAt, new ConsoleListener(out, nodes > 1));
            RunReport report = run.report();
            if (report == null) {
                run.log().forEach(out::println);
                return RunReport.FAILED;
            }
            if (!dryRun) {
                FinishPage finish = flow.page(FinishPage.class);
                if (finish != null) {
                    flow.run(() -> {
                        try {
                            finish.onEnter();
                            if (finish.getMessage() != null) {
                                out.println(finish.getMessage());
                            }
                            finish.onFinish();
                        } catch (RuntimeException e) {
                            out.println(I18n.t("headless.finishError", PageFlow.rootMessage(e)));
                        }
                    });
                }
                if (flow.isResponseChanged()) {
                    updatedResponse = flow.responseFile(ResponseFiles.Mode.SAVE);
                }
            }
            return report.exitCode();
        } finally {
            flow.close();
        }
    }

    /** 依次检查每个可见页面，收集全部问题。 */
    public static List<String> validatePages(PageFlow flow) {
        List<String> problems = new ArrayList<>();
        for (InstallerPage p : flow.pages()) {
            if (p instanceof SummaryPage) {
                for (Field f : p.getFields()) {
                    FieldError e = f.isValue() && f.isVisible(flow.vars()) ? flow.vars().validate(f) : null;
                    if (e != null) {
                        problems.add("[" + p.getTitle() + "] " + I18n.t("common.keyPrefix", f.getKey()) + e.message());
                    }
                }
                continue;
            }
            if (p instanceof InstallPage || p instanceof FinishPage) {
                continue;
            }
            if (!flow.isVisible(p)) {
                continue;
            }
            flow.run(() -> {
                try {
                    p.onEnter();
                } catch (RuntimeException e) {
                    problems.add("[" + p.getTitle() + "] " + PageFlow.rootMessage(e));
                }
            });
            List<Result> results = flow.evaluate(p);
            boolean error = false;
            for (Result r : results) {
                if (r.isError()) {
                    error = true;
                    problems.add("[" + p.getTitle() + "] " + (r.key() == null ? "" : I18n.t("common.keyPrefix", r.key())) + r.message());
                } else if (r.isWarn()) {
                    flow.interaction().message(p, Result.Level.WARN, r.message());
                }
            }
            if (!error) {
                boolean ok = flow.call(() -> {
                    try {
                        String question = p.confirmation();
                        if (question != null && !flow.interaction().confirm(question)) {
                            problems.add("[" + p.getTitle() + "] " + I18n.t("headless.notConfirmed"));
                            return true;
                        }
                        return p.onNext();
                    } catch (RuntimeException e) {
                        problems.add("[" + p.getTitle() + "] " + PageFlow.rootMessage(e));
                        return true;
                    }
                });
                if (!ok) {
                    problems.add(I18n.t("headless.onNextFalse", p.getTitle()));
                }
            }
        }
        return problems;
    }

    private void printPlan(PageFlow flow) {
        try {
            printPlan(out, flow.planDescription());
        } catch (RuntimeException e) {
            out.println(I18n.t("web.plan.failed", PageFlow.rootMessage(e)));
        }
    }

    /** 每个节点将要执行的步骤（安装和卸载共用）。 */
    public static void printPlan(java.io.PrintStream out, Map<String, List<String>> plan) {
        out.println(I18n.t("headless.plan"));
        plan.forEach((node, steps) -> {
            out.println(I18n.t("headless.planNode", node));
            for (int i = 0; i < steps.size(); i++) {
                out.println("    " + (i + 1) + ". " + steps.get(i));
            }
        });
    }

    /** 不完整的响应文件中缺少的项（MISSING），供测试使用。 */
    static List<FieldError> missing(PageFlow flow) {
        List<FieldError> out = new ArrayList<>();
        for (var f : flow.vars().defs()) {
            if (flow.included(f)) {
                FieldError e = flow.vars().validate(f);
                if (e != null && e.kind() == FieldError.Kind.MISSING) {
                    out.add(e);
                }
            }
        }
        return out;
    }
}
