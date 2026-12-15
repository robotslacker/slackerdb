package org.slackerdb.installer.internal.ui.web;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.InstallerRuntime;
import org.slackerdb.installer.internal.cli.CliArgs;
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

    public static int start(org.slackerdb.installer.InstallerApp installer, InstallerRuntime runtime, CliArgs cli) {
        int port = cli.port() != null ? cli.port() : DEFAULT_PORT;
        String bind = cli.bind() != null ? cli.bind() : "0.0.0.0";
        try (ServerSocket s = new ServerSocket(port, 1, InetAddress.getByName(bind))) {
            s.setReuseAddress(true);
        } catch (IOException e) {
            System.err.println(I18n.t("web.cannotListen", bind, port, e.getMessage()));
            return 1;
        }
        WebSession.init(installer, runtime);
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
        System.out.println(I18n.t("web.starting", runtime.product().displayName(), runtime.product().version()));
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
        System.out.println(I18n.t("web.started"));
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
        System.out.println(I18n.t("web.tunnelHint"));
        System.out.println(I18n.t("web.tunnelCommand", port, port));
        System.out.println(I18n.t("web.tunnelOpen", port));
        System.out.println();
        System.out.println(I18n.t("web.noAuth"));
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
