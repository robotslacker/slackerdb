package org.slackerdb.installer.internal;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.InstallerApp;
import org.slackerdb.installer.internal.cli.CliArgs;
import org.slackerdb.installer.internal.cli.ConsoleListener;
import org.slackerdb.installer.internal.engine.RunOptions;
import org.slackerdb.installer.internal.engine.RunReport;
import org.slackerdb.installer.internal.engine.UninstallAction;
import org.slackerdb.installer.internal.engine.UninstallSpec;
import org.slackerdb.installer.internal.response.DeploymentSpec;
import org.slackerdb.installer.internal.response.Mode;
import org.slackerdb.installer.internal.flow.HeadlessRunner;
import org.slackerdb.installer.internal.flow.PageFlow;
import org.slackerdb.installer.internal.flow.ResponseFiles;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * main 的实现：按参数选择 Web 向导、终端安装、输出样例、帮助或版本。
 *
 * <p>安装包目录（含 payload/）的确定顺序：{@code --package-home} → 系统属性 {@code installer.home}
 * （install.sh/bat 设置）→ 当前目录。目录下没有 payload/ 时视为没有安装包（开发期）。</p>
 */
public final class Launcher {

    public static final String LAUNCHER_PROPERTY = "installer.launcher";
    public static final String HOME_PROPERTY = "installer.home";

    private Launcher() {
    }

    public static void launch(InstallerApp app, String[] args) {
        int code = run(app, args);
        if (!WebEntry.started()) {
            System.exit(code);
        }
    }

    public static int run(InstallerApp app, String[] args) {
        CliArgs cli = CliArgs.parse(args);
        I18n.setLanguage(I18n.resolve(cli.lang(), app.getDefaultLanguage()));
        String launcher = System.getProperty(LAUNCHER_PROPERTY, "install.sh");
        if (cli.help()) {
            System.out.print(CliArgs.usage(launcher));
            return 0;
        }
        if (!cli.errors().isEmpty()) {
            cli.errors().forEach(e -> System.err.println(I18n.t("launcher.badArgs", e)));
            System.err.print(CliArgs.usage(launcher));
            return 1;
        }
        if (cli.version()) {
            System.out.println(app.getProductName() + " " + app.getVersion());
            return 0;
        }
        InstallerRuntime runtime;
        try {
            runtime = runtime(app, packageHome(cli)).build();
        } catch (RuntimeException e) {
            System.err.println(I18n.t("launcher.initFailed", e.getMessage()));
            return 2;
        }
        if (cli.printSample()) {
            System.out.print(sample(app, runtime));
            return 0;
        }
        if (cli.uninstall()) {
            return uninstall(app, runtime, cli, System.out);
        }
        if (cli.headless()) {
            return new HeadlessRunner(app, runtime, System.out).run(cli.responseFile(), cli.dryRun(), cli.yes(), null);
        }
        return WebEntry.start(app, runtime, cli);
    }

    /**
     * 卸载：停止并注销服务，删除程序目录；数据目录默认保留。
     *
     * <ul>
     *   <li>{@code --uninstall --install-dir <目录>}：卸载本机；</li>
     *   <li>{@code --uninstall -f <安装用的响应文件>}：按响应文件的部署模式、节点、SSH 登录和程序目录卸载，
     *       集群时在每个节点上执行（{@code --install-dir} 可以改用另一个目录）。</li>
     * </ul>
     *
     * 终端从不等待输入：真正执行必须加 {@code --yes}，不加时只列出计划（等同 {@code --dry-run}）并返回 1。
     */
    static int uninstall(InstallerApp app, InstallerRuntime runtime, CliArgs cli, java.io.PrintStream out) {
        UninstallSpec spec;
        if (cli.responseFile() != null) {
            String text;
            try {
                text = Files.readString(cli.responseFile(), java.nio.charset.StandardCharsets.UTF_8);
            } catch (java.io.IOException e) {
                out.println(I18n.t("headless.cannotRead", cli.responseFile(), e.getMessage()));
                return RunReport.NOT_STARTED;
            }
            spec = uninstallSpec(app, runtime, text, out);
            if (spec == null) {
                return RunReport.NOT_STARTED;
            }
            if (cli.installDir() != null) {
                spec.getDeployment().setInstallDir(cli.installDir());
            }
        } else {
            spec = new UninstallSpec();
            spec.setAction("uninstall");
            DeploymentSpec d = spec.getDeployment();
            d.setMode(Mode.LOCAL);
            d.setPlatform(runtime.localPlatform().id());
            d.setInstallDir(cli.installDir());
        }
        spec.setRemoveData(cli.removeData());
        return runUninstall(runtime, spec, cli.dryRun(), cli.yes(), out);
    }

    /**
     * 由安装用的响应文件得到卸载参数：只取部署模式、程序目录、节点和 SSH 登录（{@code ${env:变量名}} 照常展开），
     * 不检查其他页面（卸载不需要它们完整）。响应文件有格式错误时打印并返回 null。
     */
    public static UninstallSpec uninstallSpec(InstallerApp app, InstallerRuntime runtime, String text,
                                              java.io.PrintStream out) {
        PageFlow flow = new PageFlow(app, runtime, HeadlessRunner.interaction(true, out), true);
        try {
            flow.start();
            var errors = ResponseFiles.load(text, flow.vars(), runtime.product());
            if (!errors.isEmpty()) {
                out.println(I18n.t("headless.invalidResponse"));
                out.print(errors.render("  "));
                return null;
            }
            var vars = flow.vars();
            UninstallSpec spec = new UninstallSpec();
            spec.setAction("uninstall");
            spec.setApiVersion(runtime.product().apiVersion());
            DeploymentSpec d = spec.getDeployment();
            d.setInstallDir(vars.getString(PageFlow.DIR));
            d.getOptions().setParallelism(runtime.parallelism());
            if (flow.isCluster()) {
                d.setMode(Mode.CLUSTER);
                org.slackerdb.installer.internal.response.SshSpec ssh = new org.slackerdb.installer.internal.response.SshSpec();
                ssh.setUser(vars.getString(PageFlow.SSH_USER));
                Integer port = vars.getInt(PageFlow.SSH_PORT);
                ssh.setPort(port == null ? 22 : port);
                ssh.setPrivateKey(vars.getString(PageFlow.SSH_KEY));
                ssh.setPassword(vars.getString(PageFlow.SSH_PASSWORD));
                ssh.setPassphrase(vars.getString(PageFlow.SSH_PASSPHRASE));
                d.setSsh(ssh);
                d.setNodes(new java.util.ArrayList<>(vars.getList(PageFlow.NODES)));
                if (d.getNodes().isEmpty()) {
                    out.println(I18n.t("headless.cannotRun"));
                    out.println("  " + I18n.t("uninstall.noNodes"));
                    return null;
                }
                // 不设统一平台：每个节点按连接时识别的平台卸载
            } else {
                d.setMode(Mode.LOCAL);
                d.setPlatform(runtime.localPlatform().id());
            }
            return spec;
        } finally {
            flow.close();
        }
    }

    /** 执行卸载；不加 {@code yes} 时只列出计划。 */
    public static int runUninstall(InstallerRuntime runtime, UninstallSpec spec, boolean dryRun, boolean yes,
                                   java.io.PrintStream out) {
        boolean dry = dryRun || !yes;
        if (!dryRun && !yes) {
            out.println(I18n.t("uninstall.needsYes"));
        }
        boolean multi = spec.getDeployment().isCluster() && spec.getDeployment().getNodes().size() > 1;
        RunReport report = runtime.engine().run(new UninstallAction(), spec,
                RunOptions.builder().dryRun(dry).listener(new ConsoleListener(out, multi)).build());
        int code = report.exitCode();
        return dry && code == RunReport.OK && !dryRun ? RunReport.NOT_STARTED : code;
    }

    /** 产品对应的运行环境构建器。 */
    public static InstallerRuntime.Builder runtime(InstallerApp app, Path packageHome) {
        ProductInfo product = new ProductInfo(app.getProductId(), app.getProductName(), app.getVersion(),
                app.getResponseFileVersion());
        return InstallerRuntime.builder(product, app.getClass().getClassLoader())
                .componentsResource(app.getComponentsResource())
                .packageHome(packageHome);
    }

    /** 带注释的响应文件样例：所有页面的所有字段。 */
    public static String sample(InstallerApp app, InstallerRuntime runtime) {
        PageFlow flow = new PageFlow(app, runtime, HeadlessRunner.interaction(false, System.out), true);
        flow.start();
        return ResponseFiles.write(flow.vars(), runtime.product(), ResponseFiles.Mode.SAMPLE, f -> true, 0);
    }

    static Path packageHome(CliArgs cli) {
        Path home = cli.packageHome();
        if (home == null && System.getProperty(HOME_PROPERTY) != null) {
            home = Path.of(System.getProperty(HOME_PROPERTY));
        }
        if (home == null) {
            home = Path.of("").toAbsolutePath();
        }
        return Files.isDirectory(home.resolve("payload")) ? home.toAbsolutePath() : null;
    }

    /** 隔离对 Web 类的引用：终端模式不会加载 Spring/Vaadin。 */
    private static final class WebEntry {
        private static volatile boolean started;

        static int start(InstallerApp app, InstallerRuntime runtime, CliArgs cli) {
            int code = org.slackerdb.installer.internal.ui.web.WebLauncher.start(app, runtime, cli);
            started = code == 0;
            return code;
        }

        static boolean started() {
            return started;
        }
    }
}
