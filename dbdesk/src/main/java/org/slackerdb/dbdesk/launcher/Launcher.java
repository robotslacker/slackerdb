package org.slackerdb.dbdesk.launcher;

import org.slackerdb.dbdesk.DbDeskApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

/**
 * DbDesk 启动器（M0-V4）：一条命令跑通"起控制台 → 探测/复用本机 dbserver → 开浏览器"。
 *
 * <p><b>它解决的不是"少敲一条命令"，而是三件事</b>：</p>
 * <ol>
 *   <li>本机 dbserver 已在跑就**复用**（按 pgwire 端口探测），不会起第二个实例抢数据目录；</li>
 *   <li>dbserver 没跑就按 {@code --port/--portX/--data/--data_dir} 起一个，并在退出时收尸；</li>
 *   <li>浏览器只在"不是 headless、且用户没有 --no-browser"时才打开 —— CI 里不能弹窗。</li>
 * </ol>
 *
 * <p><b>参数</b>：</p>
 * <pre>
 *   --port &lt;n&gt;         控制台端口（默认 8090，等价于 --server.port）
 *   --no-browser       不打开浏览器（CI / 远程）
 *   --no-server        完全不管 dbserver（只起控制台）
 *   --server-jar &lt;路径&gt; 指定 dbserver standalone jar（默认自动找 ../dbserver/target/…-standalone.jar）
 *   --server-port &lt;n&gt;  pgwire 端口（默认 4409）
 *   --server-port-x &lt;n&gt; 管理端口（默认 8409）
 *   --server-data &lt;名&gt;  数据库名（默认 m0）
 *   --server-data-dir &lt;路径&gt; 数据目录（默认 dbdesk/target/&lt;data&gt;db）
 * </pre>
 *
 * <p>其余参数原样交给 Spring Boot（例如 {@code --logging.level.root=DEBUG}）。</p>
 */
public final class Launcher {

    private static final int DEFAULT_CONSOLE_PORT = 8090;
    private static final int DEFAULT_SERVER_PORT = 4409;
    private static final int DEFAULT_SERVER_PORT_X = 8409;
    private static final String DEFAULT_SERVER_DATA = "m0";
    private static final Duration SERVER_START_TIMEOUT = Duration.ofSeconds(60);

    private final Options options = new Options();
    private Process serverProcess;

    public static void main(String[] args) {
        new Launcher().run(args);
    }

    private void run(String[] args) {
        List<String> springArgs = options.parse(args);
        if (options.help) {
            System.out.println(Options.USAGE);
            return;
        }

        if (!options.noServer) {
            ensureServer();
        }

        springArgs.add("--server.port=" + options.consolePort);
        Runtime.getRuntime().addShutdownHook(new Thread(this::stopServer, "dbdesk-launcher-shutdown"));

        int port = options.consolePort;
        if (!options.noBrowser) {
            Thread opener = new Thread(() -> openBrowserWhenReady(port), "dbdesk-browser-opener");
            opener.setDaemon(true);
            opener.start();
        }

        new SpringApplicationBuilder(DbDeskApplication.class)
                .run(springArgs.toArray(String[]::new));
    }

    // --------------------------------------------------------------- dbserver

    private void ensureServer() {
        if (isPortOpen(options.serverPort)) {
            System.out.printf("[launcher] dbserver 已在 %d 端口运行，复用（不重复启动）%n", options.serverPort);
            return;
        }
        Path jar = locateServerJar();
        if (jar == null) {
            System.err.println("[launcher] 没找到 dbserver standalone jar，跳过；控制台以「无服务端」模式启动"
                    + "（可用 --server-jar 指定，或 --no-server 显式关闭）");
            return;
        }

        Path dataDir = options.serverDataDir != null
                ? Paths.get(options.serverDataDir)
                : Paths.get("target", options.serverData + "db");
        try {
            Files.createDirectories(dataDir);
        } catch (IOException e) {
            System.err.println("[launcher] 数据目录创建失败：" + dataDir + " -> " + e.getMessage());
            return;
        }

        List<String> command = new ArrayList<>(List.of(
                javaExecutable(), "-jar", jar.toString(),
                "start",
                "--port", String.valueOf(options.serverPort),
                "--portX", String.valueOf(options.serverPortX),
                "--data", options.serverData,
                "--data_dir", dataDir.toAbsolutePath().toString()));
        try {
            System.out.println("[launcher] 启动 dbserver: " + String.join(" ", command));
            serverProcess = new ProcessBuilder(command)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
        } catch (IOException e) {
            System.err.println("[launcher] dbserver 启动失败：" + e.getMessage());
            return;
        }

        long deadline = System.nanoTime() + SERVER_START_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (isPortOpen(options.serverPort)) {
                System.out.printf("[launcher] dbserver 就绪（pid=%d, pgwire=%d, admin=%d）%n",
                        serverProcess.pid(), options.serverPort, options.serverPortX);
                return;
            }
            if (!serverProcess.isAlive()) {
                System.err.println("[launcher] dbserver 启动后退出了，控制台继续（无服务端）");
                return;
            }
            sleep(200);
        }
        System.err.printf("[launcher] 等 dbserver 超时（%d s），控制台继续%n", SERVER_START_TIMEOUT.toSeconds());
    }

    private Path locateServerJar() {
        if (options.serverJar != null) {
            Path explicit = Paths.get(options.serverJar);
            return Files.isRegularFile(explicit) ? explicit : null;
        }
        String fromEnv = System.getenv("DBDESK_SERVER_JAR");
        if (fromEnv != null && !fromEnv.isBlank()) {
            Path path = Paths.get(fromEnv);
            if (Files.isRegularFile(path)) {
                return path;
            }
        }
        // 从当前目录往上找 dbserver/target/*-standalone.jar（源码树里直接跑时用）
        Path dir = Paths.get("").toAbsolutePath();
        for (int depth = 0; depth < 3 && dir != null; depth++) {
            Path candidateDir = dir.resolve("dbserver").resolve("target");
            if (Files.isDirectory(candidateDir)) {
                try (Stream<Path> files = Files.list(candidateDir)) {
                    Path found = files
                            .filter(p -> p.getFileName().toString().endsWith("-standalone.jar"))
                            .findFirst()
                            .orElse(null);
                    if (found != null) {
                        return found;
                    }
                } catch (IOException ignored) {
                    // 继续往上找
                }
            }
            dir = dir.getParent();
        }
        return null;
    }

    private void stopServer() {
        if (serverProcess != null && serverProcess.isAlive()) {
            System.out.println("[launcher] 停止由本进程启动的 dbserver");
            serverProcess.destroy();
        }
    }

    // ---------------------------------------------------------------- browser

    private void openBrowserWhenReady(int port) {
        // 等控制台真的能响应再开浏览器，避免打开一个"连接被拒绝"的页面
        for (int i = 0; i < 120; i++) {
            if (isPortOpen(port)) {
                break;
            }
            sleep(250);
        }
        String url = "http://127.0.0.1:" + port + "/";
        try {
            if (isWindows()) {
                new ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", url).start();
            } else if (java.awt.Desktop.isDesktopSupported()) {
                java.awt.Desktop.getDesktop().browse(URI.create(url));
            } else {
                System.out.println("[launcher] 打开浏览器：" + url);
            }
            System.out.println("[launcher] 已打开 " + url);
        } catch (IOException e) {
            System.out.println("[launcher] 打不开浏览器（" + e.getMessage() + "），请手动访问 " + url);
        }
    }

    // ------------------------------------------------------------------ utils

    private static boolean isPortOpen(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 300);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static String javaExecutable() {
        String exe = isWindows() ? "java.exe" : "java";
        return Paths.get(System.getProperty("java.home"), "bin", exe).toString();
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 命令行参数（解析结果）。 */
    static final class Options {
        static final String USAGE = """
                用法：java -jar slackerdb-dbdesk-<version>.jar [选项] [--spring 参数…]

                  --port <n>              控制台端口（默认 8090）
                  --no-browser            不打开浏览器
                  --no-server             不启动/探测 dbserver
                  --server-jar <路径>      dbserver standalone jar
                  --server-port <n>       pgwire 端口（默认 4409）
                  --server-port-x <n>     管理端口（默认 8409）
                  --server-data <名>      数据库名（默认 m0）
                  --server-data-dir <路径> 数据目录（默认 target/<名>db）
                  --help                  显示本帮助
                """;

        int consolePort = DEFAULT_CONSOLE_PORT;
        int serverPort = DEFAULT_SERVER_PORT;
        int serverPortX = DEFAULT_SERVER_PORT_X;
        String serverData = DEFAULT_SERVER_DATA;
        String serverDataDir;
        String serverJar;
        boolean noBrowser;
        boolean noServer;
        boolean help;

        /** 返回要转交给 Spring Boot 的参数。 */
        List<String> parse(String[] args) {
            List<String> springArgs = new ArrayList<>();
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "--port" -> consolePort = Integer.parseInt(args[++i]);
                    case "--no-browser" -> noBrowser = true;
                    case "--no-server" -> noServer = true;
                    case "--server-jar" -> serverJar = args[++i];
                    case "--server-port" -> serverPort = Integer.parseInt(args[++i]);
                    case "--server-port-x" -> serverPortX = Integer.parseInt(args[++i]);
                    case "--server-data" -> serverData = args[++i];
                    case "--server-data-dir" -> serverDataDir = args[++i];
                    case "--help", "-h" -> help = true;
                    default -> springArgs.add(arg);
                }
            }
            return springArgs;
        }
    }

    // 仅供测试/排查：把参数原样描述出来（不解析），便于断言"未知参数会转交 Spring"
    static List<String> describe(String[] args) {
        return Arrays.asList(args);
    }
}
