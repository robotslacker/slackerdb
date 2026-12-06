package org.slackerdb.installer.framework;

import org.slackerdb.installer.framework.cli.CliArgs;
import org.slackerdb.installer.framework.cli.CliRunner;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 安装程序的 main 入口：按参数选择终端模式或 Web 向导。
 *
 * <pre>
 * public static void main(String[] args) {
 *     Installer.launch(new DemoInstaller(), args);
 * }
 * </pre>
 *
 * <p>安装包目录（含 payload/）的确定顺序：{@code --package-home} → 系统属性 {@code installer.home}
 * （install.sh/bat 设置）→ 当前目录。目录下没有 payload/ 时视为没有安装包（开发期）。</p>
 */
public final class Installer {

    /** 启动脚本名，显示在用法说明中。 */
    public static final String LAUNCHER_PROPERTY = "installer.launcher";
    public static final String HOME_PROPERTY = "installer.home";

    private Installer() {
    }

    public static void launch(InstallerApplication app, String[] args) {
        int code = run(app, args);
        if (!WebEntry.started()) {
            System.exit(code);
        }
    }

    /** 与 {@link #launch} 相同，但返回退出码而不退出 JVM（Web 模式下在服务器启动后立即返回 0）。 */
    public static int run(InstallerApplication app, String[] args) {
        CliArgs cli = CliArgs.parse(args);
        String launcher = System.getProperty(LAUNCHER_PROPERTY, "install.sh");
        if (cli.help()) {
            System.out.print(CliArgs.usage(launcher));
            return 0;
        }
        if (!cli.errors().isEmpty()) {
            cli.errors().forEach(e -> System.err.println("参数错误：" + e));
            System.err.print(CliArgs.usage(launcher));
            return 1;
        }
        if (cli.version()) {
            ProductInfo p = app.product();
            System.out.println(p.displayName() + " " + p.version() + "（响应文件版本 " + p.apiVersion() + "）");
            return 0;
        }
        InstallerRuntime runtime;
        try {
            runtime = InstallerRuntime.builder(app).packageHome(packageHome(cli)).build();
        } catch (RuntimeException e) {
            System.err.println("安装程序初始化失败：" + e.getMessage());
            return 2;
        }
        if (cli.printSample() != null) {
            return new CliRunner(runtime, System.out).printSample(cli.printSample());
        }
        if (cli.headless()) {
            return new CliRunner(runtime, System.out).run(cli.responseFile(), cli.dryRun());
        }
        // Web 模式：Spring/Vaadin 的类只在这里才加载
        return WebEntry.start(runtime, cli);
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

    /** 隔离对 Web 类的引用，终端模式不会触发 Spring/Vaadin 的类加载。 */
    private static final class WebEntry {
        private static volatile boolean started;

        static int start(InstallerRuntime runtime, CliArgs cli) {
            int code = org.slackerdb.installer.framework.ui.web.WebLauncher.start(runtime, cli);
            started = code == 0;
            return code;
        }

        static boolean started() {
            return started;
        }
    }
}
