package org.slackerdb.installer.framework.cli;

import org.slackerdb.installer.framework.InstallerRuntime;
import org.slackerdb.installer.framework.engine.AbortSignal;
import org.slackerdb.installer.framework.engine.RunOptions;
import org.slackerdb.installer.framework.engine.RunReport;
import org.slackerdb.installer.framework.response.FieldError;
import org.slackerdb.installer.framework.response.LoadResult;
import org.slackerdb.installer.framework.response.ResponseFileWriter;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** 终端模式（headless）：加载完整响应文件 → 执行 → 报告。终端从不提问（D10）。 */
public final class CliRunner {

    private final InstallerRuntime runtime;
    private final PrintStream out;

    public CliRunner(InstallerRuntime runtime, PrintStream out) {
        this.runtime = runtime;
        this.out = out;
    }

    public int run(Path file, boolean dryRun) {
        out.println(runtime.product().displayName() + " " + runtime.product().version() + " 安装程序");
        out.println("响应文件：" + file.toAbsolutePath());
        LoadResult loaded = runtime.loader().load(file);
        if (!loaded.canRunHeadless()) {
            printProblems(loaded);
            return RunReport.NOT_STARTED;
        }
        AbortSignal abort = new AbortSignal();
        Thread hook = new Thread(() -> {
            abort.request();
            out.println("\n收到中断：当前步骤完成后停止，并回滚未完成的节点…");
        });
        Runtime.getRuntime().addShutdownHook(hook);
        RunReport report;
        try {
            boolean multi = loaded.spec().getDeployment().targetNodes().size() > 1;
            report = runtime.engine().run(loaded.action(), loaded.spec(), RunOptions.builder().dryRun(dryRun)
                    .abort(abort).listener(new ConsoleListener(out, multi)).build());
        } finally {
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException ignored) {
                // JVM 正在退出
            }
        }
        if (report.updatedSpec() != null) {
            Path updated = updatedName(file);
            try {
                Files.writeString(updated, ResponseFileWriter.write(report.updatedSpec(), ResponseFileWriter.Mode.SAVE,
                        ResponseFileWriter.standardHeader(runtime.product().displayName(), 0)), StandardCharsets.UTF_8);
                report.updatedSpecFile(updated);
                out.println("已生成更新后的响应文件：" + updated + "（敏感值未写入，使用前请补上）");
            } catch (IOException e) {
                out.println("写入更新后的响应文件失败：" + e.getMessage());
            }
        }
        return report.exitCode();
    }

    /** {@code install.yaml} → {@code install.new.yaml}。 */
    public static Path updatedName(Path file) {
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : ".yaml";
        return file.toAbsolutePath().resolveSibling(base + ".new" + ext);
    }

    private void printProblems(LoadResult r) {
        out.println();
        print("格式错误", r.format());
        print("缺少必填项", r.missing());
        print("未知字段", r.unknown());
        print("不符合规则", r.business());
        if (!r.missing().isEmpty() && r.format().isEmpty()) {
            out.println("终端模式需要完整的响应文件。可以补全后重试，或不带 -f 启动 Web 向导加载该文件继续填写。");
        }
        out.println("未做任何改动。");
    }

    private void print(String title, List<FieldError> errors) {
        if (errors.isEmpty()) {
            return;
        }
        out.println(title + "：");
        for (FieldError e : errors) {
            out.println("  " + (e.path().isEmpty() ? "" : e.path() + "：") + e.message());
        }
    }

    /** {@code --print-sample <动作>}。 */
    public int printSample(String actionName) {
        if (runtime.registry().action(actionName).isEmpty()) {
            out.println("未知动作：" + actionName + "，可选："
                    + String.join(" / ", runtime.registry().actions().stream().map(a -> a.name()).toList()));
            return RunReport.NOT_STARTED;
        }
        out.print(ResponseFileWriter.write(runtime.newSpec(actionName), ResponseFileWriter.Mode.SAMPLE,
                List.of(runtime.product().displayName() + " 响应文件模板：" + actionName,
                        "填写后执行：install.sh -f <本文件>（终端要求全部必填项都已填写）")));
        return RunReport.OK;
    }
}
