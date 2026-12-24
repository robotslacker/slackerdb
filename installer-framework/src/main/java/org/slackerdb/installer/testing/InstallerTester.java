package org.slackerdb.installer.testing;

import java.util.TreeSet;
import java.util.ArrayList;
import org.slackerdb.installer.Language;
import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.Host;
import org.slackerdb.installer.InstallerApp;
import org.slackerdb.installer.InstallerPage;
import org.slackerdb.installer.SummaryPage;
import org.slackerdb.installer.internal.InstallerRuntime;
import org.slackerdb.installer.internal.Launcher;
import org.slackerdb.installer.internal.flow.HeadlessRunner;
import org.slackerdb.installer.internal.flow.HostImpl;
import org.slackerdb.installer.internal.flow.PageFlow;
import org.slackerdb.installer.internal.flow.ResponseFiles;
import org.slackerdb.installer.internal.flow.UninstallForm;
import org.slackerdb.installer.internal.engine.RunReport;
import org.slackerdb.installer.internal.response.ValidationErrors;
import org.slackerdb.installer.internal.target.Platform;
import org.slackerdb.installer.internal.target.Privilege;
import org.slackerdb.installer.internal.target.TargetConnector;
import org.slackerdb.installer.internal.target.TargetException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 安装程序测试工具：用真实的页面、校验和引擎，在临时目录里执行响应文件，不需要虚拟机、root 或浏览器。
 *
 * <pre>
 * InstallerTester t = InstallerTester.of(DemoInstaller.class, tmp).packageHome(pkg);
 * TestRun run = t.run("""
 *     install:
 *       dir: ${root}/demo
 *     demo:
 *       port: 7000
 *     """);
 * assertEquals(0, run.exitCode(), run.output());
 * assertTrue(run.exists("demo/conf/demo.conf"));
 * </pre>
 *
 * <ul>
 *   <li>响应文件中的 {@code ${root}} 替换为临时目录。</li>
 *   <li>所有目标机都是 {@link TempDirTarget}：文件真实写入临时目录；特权命令只记录不执行；
 *       系统探测结果可以用 {@code target(节点).fakeProbe()} 设定。默认 linux-x64、root 权限。</li>
 *   <li>页面上的 confirm() 默认回答“是”（等同 {@code --yes}），可以用 {@link #answerYes(boolean)} 修改。</li>
 * </ul>
 */
public final class InstallerTester {

    private final Class<? extends InstallerApp> appClass;
    private final Path root;
    private Path packageHome;
    private final Map<String, String> env = new HashMap<>();
    private Language language = Language.ZH;
    private Platform platform = Platform.LINUX_X64;
    private Privilege privilege = Privilege.ROOT;
    private final Map<String, TempDirTarget> targets = new LinkedHashMap<>();
    private final Set<String> unreachable = new HashSet<>();
    private final Map<String, Platform> nodePlatforms = new HashMap<>();
    private final Map<String, java.util.Optional<org.slackerdb.installer.internal.response.SshSpec>> logins =
            new java.util.concurrent.ConcurrentHashMap<>();
    private boolean yes = true;

    private InstallerTester(Class<? extends InstallerApp> appClass, Path root) {
        this.appClass = appClass;
        this.root = root.toAbsolutePath();
    }

    /** 界面语言（缺省中文）。之后的 run/validate/sample/page 都用这种语言。 */
    public InstallerTester language(Language language) {
        this.language = language;
        return this;
    }

    private InstallerApp app() {
        I18n.setLanguage(language);
        return InstallerApp.create(appClass);
    }

    /**
     * 检查产品的消息文件：中文和英文的 key 是否一致，以及已经运行过的场景中有没有用到未定义的 key
     * （界面上会显示成 {@code ??key??}）。返回问题列表，没有问题时为空。建议在测试的最后调用：
     * <pre>assertEquals(List.of(), tester.missingMessages());</pre>
     */
    public List<String> missingMessages() {
        app();
        List<String> out = new ArrayList<>();
        for (I18n.Bundle b : I18n.bundles()) {
            if (b.baseName().equals(I18n.FRAMEWORK_BUNDLE) || !I18n.exists(b, Language.ZH) && !I18n.exists(b, Language.EN)) {
                continue;
            }
            Set<String> zh = I18n.keys(b, Language.ZH);
            Set<String> en = I18n.keys(b, Language.EN);
            for (String k : zh) {
                if (!en.contains(k)) {
                    out.add(I18n.t("test.missingInBundle", b.baseName() + Language.EN.fileSuffix() + ".properties", k));
                }
            }
            for (String k : en) {
                if (!zh.contains(k)) {
                    out.add(I18n.t("test.missingInBundle", b.baseName() + ".properties", k));
                }
            }
        }
        for (String k : new TreeSet<>(I18n.missingKeys())) {
            out.add(I18n.t("test.undefinedKey", k));
        }
        return out;
    }

    public static InstallerTester of(Class<? extends InstallerApp> appClass, Path tempDir) {
        return new InstallerTester(appClass, tempDir);
    }

    /** 安装包目录（用 {@link TestPayloads} 生成）。 */
    public InstallerTester packageHome(Path home) {
        this.packageHome = home;
        return this;
    }

    public InstallerTester env(String name, String value) {
        env.put(name, value);
        return this;
    }

    /** 目标机平台（默认 linux-x64），如 {@code "windows-x64"}。 */
    public InstallerTester platform(String platformId) {
        this.platform = Platform.of(platformId);
        targets.clear();
        return this;
    }

    /** 目标机是否有 root 权限（默认有）；没有时可以测试“写入 root 脚本”的路径。 */
    public InstallerTester root(boolean isRoot) {
        this.privilege = isRoot ? Privilege.ROOT : Privilege.USER;
        targets.clear();
        return this;
    }

    /** 页面 confirm() 的回答（默认“是”）。 */
    public InstallerTester answerYes(boolean yes) {
        this.yes = yes;
        return this;
    }

    /** 单独指定某个节点的平台（缺省用 {@link #platform(String)} 的值），用于测试混合平台的集群。 */
    public synchronized InstallerTester nodePlatform(String node, String platformId) {
        nodePlatforms.put(node, Platform.of(platformId));
        targets.remove(node);
        return this;
    }

    /** 让某个节点连接失败。 */
    public InstallerTester unreachable(String node) {
        unreachable.add(node);
        return this;
    }

    /** 某个节点（本机为 {@code local}）的目标机，可以改它的 {@code fakeProbe()} 模拟环境问题。 */
    public synchronized TempDirTarget target(String node) {
        return targets.computeIfAbsent(node,
                n -> new TempDirTarget(n, nodePlatforms.getOrDefault(n, platform), privilege));
    }

    /** 某个节点的 {@link Host}（单测页面的 checkXxx 方法用）。 */
    public Host host(String node) {
        return new HostImpl(target(node), () -> null);
    }

    public Path root() {
        return root;
    }

    InstallerRuntime runtime() {
        return Launcher.runtime(app(), packageHome)
                .logsDir(root.resolve(".installer-logs"))
                .env(env::get)
                .connector(connector())
                .localPlatform(platform)
                .parallelism(1)
                .build();
    }

    private TargetConnector connector() {
        return (node, deployment) -> {
            if (unreachable.contains(node)) {
                throw new TargetException(I18n.t("test.connectionRefused", node));
            }
            logins.put(node, java.util.Optional.ofNullable(deployment.sshOf(node)));
            return target(node);
        };
    }

    /** 最近一次连接某个节点时使用的登录；没有连接过或不走 SSH 时为 null。 */
    public org.slackerdb.installer.internal.response.SshSpec login(String node) {
        return logins.getOrDefault(node, java.util.Optional.empty()).orElse(null);
    }

    public String expand(String yaml) {
        return yaml.replace("${root}", root.toString());
    }

    // ------------------------------------------------------------------ 执行

    /** 像 {@code install.sh -f} 一样执行。 */
    public TestRun run(String yaml) {
        return execute(yaml, false, null);
    }

    /** 预演：校验、连接、检查，不做改动（{@code --dry-run}）。 */
    public TestRun dryRun(String yaml) {
        return execute(yaml, true, null);
    }

    /** 在 id 为 {@code actionId} 的动作（可写成 {@code 节点:动作id}）处注入故障，用来验证回滚。 */
    public TestRun runFailingAt(String yaml, String actionId) {
        return execute(yaml, false, actionId);
    }

    private TestRun execute(String yaml, boolean dryRun, String failAt) {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(buf, true, StandardCharsets.UTF_8);
        InstallerRuntime rt = runtime();
        HeadlessRunner runner = new HeadlessRunner(app(), rt, out);
        int code = runner.runText(expand(yaml), dryRun, yes, failAt);
        PageFlow f = runner.flow();
        return new TestRun(this, code, buf.toString(StandardCharsets.UTF_8),
                f == null || f.install() == null ? null : f.install().report(), runner.updatedResponse());
    }

    /**
     * 像 {@code install.sh --uninstall -f <响应文件> --yes} 一样卸载（集群时连到各节点的测试目标机）。
     *
     * @param yaml       安装用的响应文件
     * @param removeData 同 {@code --remove-data}
     * @param dryRun     同 {@code --dry-run}
     */
    public TestRun uninstall(String yaml, boolean removeData, boolean dryRun) {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(buf, true, StandardCharsets.UTF_8);
        InstallerRuntime rt = runtime();
        var spec = Launcher.uninstallSpec(app(), rt, expand(yaml), null, out);
        int code;
        if (spec == null) {
            code = 1;
        } else {
            spec.setRemoveData(removeData);
            code = Launcher.runUninstall(rt, spec, dryRun, true, out);
        }
        return new TestRun(this, code, buf.toString(StandardCharsets.UTF_8), null, null);
    }

    /**
     * 像 Web 向导的卸载页一样卸载：先把 {@code yaml} 加载进向导（可以为 null），卸载页的初值取自向导，
     * 再用 {@code edit} 修改（相当于在页面上填写），最后预演或执行。
     */
    public TestRun uninstallFromWizard(String yaml, java.util.function.Consumer<UninstallForm> edit, boolean dryRun) {
        PageFlow flow = startFlow(yaml);
        try {
            UninstallForm form = UninstallForm.from(flow);
            if (edit != null) {
                edit.accept(form);
            }
            List<String> problems = form.problems();
            if (!problems.isEmpty()) {
                return new TestRun(this, 1, String.join("\n", problems), null, null);
            }
            PageFlow.InstallRun run = flow.startUninstall(form.toSpec(flow.runtime()), dryRun);
            RunReport r = run.report();
            return new TestRun(this, r == null ? 2 : r.exitCode(), String.join("\n", run.log()), r, null);
        } finally {
            flow.close();
        }
    }

    /**
     * 像 Web 向导一样安装：在欢迎页加载 {@code yaml}，快进到摘要页，点“开始安装”并等待完成，进入完成页。
     * 没有快进到摘要页时抛出 AssertionError，说明停在哪一页、为什么。
     */
    public TestRun runFromWizard(String yaml) {
        InstallerRuntime rt = runtime();
        PageFlow flow = new PageFlow(app(), rt,
                HeadlessRunner.interaction(yes, new PrintStream(new ByteArrayOutputStream())), false);
        try {
            flow.start();
            ValidationErrors e = flow.load(expand(yaml));
            InstallerPage at = flow.currentPage();
            if (!e.isEmpty() || !(at instanceof SummaryPage)) {
                throw new AssertionError(e.render("  ") + at.getTitle() + ": " + flow.status(at).fieldErrors() + flow.status(at).messages());
            }
            flow.next();
            while (!flow.install().finished()) {
                Thread.sleep(20);
            }
            flow.next();
            RunReport r = flow.install().report();
            return new TestRun(this, r == null ? 2 : r.exitCode(), String.join("\n", flow.install().log()), r,
                    flow.isResponseChanged() ? flow.responseFile(ResponseFiles.Mode.SAVE) : null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } finally {
            flow.close();
        }
    }

    /** 只检查响应文件（不连接执行）：返回所有问题；为空表示可以在终端直接执行。 */
    public List<String> validate(String yaml) {
        PageFlow flow = startFlow(yaml);
        try {
            return HeadlessRunner.validatePages(flow);
        } finally {
            flow.close();
        }
    }

    /** 响应文件样例（{@code --print-sample} 的输出）。 */
    public String sample() {
        InstallerRuntime rt = runtime();
        return Launcher.sample(app(), rt);
    }

    /**
     * 创建全部页面并加载响应文件，返回其中某一页（可以直接调用它的回调做单元测试）。
     */
    public <P extends InstallerPage> P page(Class<P> type, String yaml) {
        PageFlow flow = startFlow(yaml);
        P p = flow.page(type);
        if (p == null) {
            throw new IllegalArgumentException(I18n.t("test.noSuchPage", type.getSimpleName()));
        }
        return p;
    }

    /** 当前变量的响应文件文本（保存模式：敏感值不写出）。 */
    public String saved(String yaml) {
        PageFlow flow = startFlow(yaml);
        return flow.responseFile(ResponseFiles.Mode.SAVE);
    }

    private PageFlow startFlow(String yaml) {
        InstallerRuntime rt = runtime();
        PageFlow flow = new PageFlow(app(), rt,
                HeadlessRunner.interaction(yes, new PrintStream(new ByteArrayOutputStream())), true);
        flow.start();
        ValidationErrors e = ResponseFiles.load(expand(yaml == null ? "" : yaml), flow.vars(), rt.product());
        if (!e.isEmpty()) {
            throw new AssertionError(I18n.t("engine.invalidResponse", e.render("  ")));
        }
        return flow;
    }

    // ------------------------------------------------------------------ 文件

    public String read(String relative) {
        try {
            return Files.readString(root.resolve(relative));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public boolean exists(String relative) {
        return Files.exists(root.resolve(relative));
    }
}
