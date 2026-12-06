package org.slackerdb.installer.framework.ui.web;

import org.slackerdb.installer.framework.InstallerRuntime;
import org.slackerdb.installer.framework.cli.CliArgs;
import org.springframework.boot.SpringApplication;

import java.awt.Desktop;
import java.awt.GraphicsEnvironment;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.SocketException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 启动 Web 向导（F-WEB-01）：默认监听 0.0.0.0:8088，打印访问地址；有图形界面时自动打开浏览器。
 * 不做任何认证（D11：安装是短暂作业，完成后请结束安装程序）。
 */
public final class WebLauncher {

    public static final int DEFAULT_PORT = 8088;

    private static volatile boolean started;

    private WebLauncher() {
    }

    /** Web 是否已启动（启动后 main 线程不能 System.exit）。 */
    public static boolean started() {
        return started;
    }

    public static int start(InstallerRuntime runtime, CliArgs cli) {
        int port = cli.port() != null ? cli.port() : DEFAULT_PORT;
        String bind = cli.bind() != null ? cli.bind() : "0.0.0.0";
        try (ServerSocket s = new ServerSocket(port, 1, InetAddress.getByName(bind))) {
            s.setReuseAddress(true);
        } catch (IOException e) {
            System.err.println("无法监听 " + bind + ":" + port + "（" + e.getMessage() + "）。端口可能已被占用，请用 --port 指定其他端口。");
            return 1;
        }
        WebState.init(runtime);
        SpringApplication app = new SpringApplication(InstallerWebApp.class);
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("server.port", port);
        props.put("server.address", bind);
        props.put("spring.main.banner-mode", "off");
        props.put("spring.application.name", runtime.product().id() + "-installer");
        props.put("logging.level.root", "WARN");
        props.put("server.servlet.session.timeout", "8h");
        props.put("vaadin.launch-browser", "false");
        app.setDefaultProperties(props);
        System.out.println(runtime.product().displayName() + " " + runtime.product().version() + " 安装向导正在启动…");
        app.run();
        started = true;
        printUrls(port, bind);
        if (!cli.noBrowser()) {
            openBrowser("http://127.0.0.1:" + port + "/");
        }
        return 0;
    }

    static void printUrls(int port, String bind) {
        System.out.println();
        System.out.println("安装向导已启动，请在浏览器中打开：");
        List<String> hosts = new ArrayList<>();
        if ("0.0.0.0".equals(bind)) {
            hosts.add("127.0.0.1");
            hosts.addAll(siteAddresses());
        } else {
            hosts.add(bind);
        }
        for (String h : hosts) {
            System.out.println("  http://" + h + ":" + port + "/");
        }
        System.out.println();
        System.out.println("如果本机端口不能从您的电脑直接访问，可以在您的电脑上执行：");
        System.out.println("  ssh -L " + port + ":127.0.0.1:" + port + " <用户>@<本机地址>");
        System.out.println("然后打开 http://127.0.0.1:" + port + "/");
        System.out.println();
        System.out.println("向导没有登录保护，完成后请按 Ctrl-C 结束安装程序。");
    }

    static List<String> siteAddresses() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) {
                    continue;
                }
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLinkLocalAddress()) {
                        out.add(a.getHostAddress());
                    }
                }
            }
        } catch (SocketException ignored) {
            // 只是打印提示
        }
        return out;
    }

    private static void openBrowser(String url) {
        try {
            if (!GraphicsEnvironment.isHeadless() && Desktop.isDesktopSupported()
                    && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(URI.create(url));
            }
        } catch (Exception ignored) {
            // 没有浏览器时用户按提示手工打开
        }
    }
}
