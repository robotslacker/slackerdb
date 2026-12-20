package org.slackerdb.dbdesk.ui;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Playwright;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * UI 测试的公共装置：怎么起 Playwright、怎么起浏览器。
 *
 * <p>两条硬约束（都是在真机上踩出来的，见 handoff §2.6）：</p>
 * <ol>
 *   <li>{@code PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1} —— 否则 {@code Playwright.create()} 会去
 *       下载 ~180 MB 的 Chromium（内网必卡）；</li>
 *   <li>统一使用系统已装的 Chrome/Chromium（{@code executablePath}），不依赖 Playwright
 *       自带的浏览器版本；Linux 没有 Edge，因此 Windows 也统一用 Chrome。</li>
 * </ol>
 */
final class UiTestSupport {

    /**
     * 浏览器路径优先级：
     * 1. {@code -Ddbdesk.ui.browser=...}
     * 2. 旧属性 {@code -Ddbdesk.ui.edge=...}（兼容）
     * 3. 按平台探测 Chrome/Chromium
     */
    private static final String BROWSER_PROPERTY = "dbdesk.ui.browser";
    private static final String LEGACY_BROWSER_PROPERTY = "dbdesk.ui.edge";
    private static final Path BROWSER = resolveBrowser();

    private UiTestSupport() {
    }

    /**
     * 给测试浏览器设置界面语言。
     *
     * <p>语言落在 cookie {@code dbdesk.lang} 上而不是本机 profile：测试之间互不影响，
     * 也不会把开发机上的 {@code ~/.slackerdb/profiles.json} 改成测试语言。</p>
     */
    static void useLanguage(com.microsoft.playwright.Page page, String lang) {
        String base = System.getProperty("dbdesk.ui.url");
        if (page == null || base == null || base.isBlank()) {
            return;
        }
        page.context().addCookies(List.of(
                new com.microsoft.playwright.options.Cookie("dbdesk.lang", lang).setUrl(base)));
    }

    /**
     * 浏览器控制台里的这条 error 算不算页面错误。
     *
     * <p>两类是浏览器自己的噪音，不算：资源 404（例如没有 favicon），以及 Chrome 对 Vaadin 的 {@code unload}
     * 监听报的权限策略告警（"Permissions policy violation: unload is not allowed in this document."）。
     * 以前每个用例各写一份过滤，有的漏了后者，于是只要 Chrome 报这条就整类失败。</p>
     */
    static boolean isPageError(com.microsoft.playwright.ConsoleMessage message) {
        return "error".equalsIgnoreCase(message.type()) && !isBrowserNoise(message.text());
    }

    static boolean isBrowserNoise(String text) {
        return text.startsWith("Failed to load resource") || text.contains("Permissions policy violation: unload");
    }

    /** 被测数据库的 JDBC 地址（{@code -Ddbdesk.it.url}），默认本机 4409 端口上的 {@code m0}。 */
    static String jdbcUrl() {
        return System.getProperty("dbdesk.it.url", "jdbc:postgresql://127.0.0.1:4409/m0");
    }

    /** 被测 dbserver 的管理口（{@code -Ddbdesk.management.url}），默认 {@code http://127.0.0.1:8409}。 */
    static String managementUrl() {
        return System.getProperty("dbdesk.management.url", "http://127.0.0.1:8409").replaceAll("/+$", "");
    }

    /**
     * 用 Connect 对话框连上被测服务器（地址取自 {@link #jdbcUrl()} 与 {@link #managementUrl()}），
     * 等顶栏显示出别名再返回。dbDesk 不会自动连接，要用 SQL 控制台、元数据树的用例都得先连。
     */
    static void connect(com.microsoft.playwright.Page page, String alias) {
        URI jdbc = URI.create(jdbcUrl().substring("jdbc:".length()));
        String database = jdbc.getPath() == null ? "" : jdbc.getPath().replaceFirst("^/", "");
        int managementPort = URI.create(managementUrl()).getPort();
        page.navigate(System.getProperty("dbdesk.ui.url").replaceAll("/+$", "") + "/main");
        page.click("#connect-server");
        page.fill("#connect-alias input", alias);
        page.fill("#connect-host input", jdbc.getHost());
        page.fill("#connect-db-port input", String.valueOf(jdbc.getPort() < 0 ? 5432 : jdbc.getPort()));
        page.fill("#connect-mgmt-port input", String.valueOf(managementPort));
        page.fill("#connect-database input", database);
        page.click("#connect-submit");
        page.waitForFunction("a => document.querySelector('#connection-status')"
                + " && document.querySelector('#connection-status').textContent.includes(a)", alias);
    }

    /**
     * 元数据树与导出用例要用的两张表，没有就建：
     * {@code m0_probe} 100 万行（导出要好几秒，来得及取消；{@code id} 为 BIGINT），{@code m0_big} 1 行（导出快、断言稳定）。
     */
    static void ensureSampleTables() throws java.sql.SQLException {
        try (java.sql.Connection connection = java.sql.DriverManager.getConnection(jdbcUrl());
             java.sql.Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS m0_probe AS SELECT range AS id,"
                    + " md5(range::VARCHAR) AS a, md5((range + 1)::VARCHAR) AS b, repeat('x', 64) AS c"
                    + " FROM range(1000000)");
            statement.execute("CREATE TABLE IF NOT EXISTS m0_big AS SELECT 1::BIGINT AS id, 'big' AS name");
        }
    }

    /** 既有用例的断言都是中文文案；显式指定中文，避免依赖开发机上的语言设置。 */
    static void useChinese(com.microsoft.playwright.Page page) {
        useLanguage(page, "zh-CN");
    }

    static void useEnglish(com.microsoft.playwright.Page page) {
        useLanguage(page, "en");
    }

    /**
     * 在列表上方的筛选框里输入 {@code text}，等列表真的只剩匹配的行再返回。
     *
     * <p>筛选框是 {@code ValueChangeMode.LAZY}：停顿一会儿服务端才重新加载列表（{@code setItems} 整批替换）。
     * 在那之前点到的是旧的行，这次点击会被 Grid 丢掉，页面停在原处（D3/D6 偶发"打不开仪表板"就是这样）。
     * 目标行在筛选前往往已经可见，所以不能只等它出现，要等列表的行数降到匹配的行数。</p>
     */
    static void filterGrid(com.microsoft.playwright.Page page, String filterId, String gridId, String text) {
        page.locator("#" + filterId + " input").fill(text);
        page.locator("#" + filterId + " input").press("Enter");
        page.waitForFunction("([grid, text]) => {"
                + " const g = document.getElementById(grid);"
                + " if (!g || !(g.size > 0)) return false;"
                + " const hits = [...g.querySelectorAll('vaadin-grid-cell-content')]"
                + "   .filter(c => c.textContent.includes(text)).length;"
                + " return hits >= g.size; }", java.util.List.of(gridId, text));
    }

    /** 仪表板设计器里当前打开的仪表板 id（保存后才稳定）。 */
    static String openDashboardId(com.microsoft.playwright.Page page) {
        return page.locator("#dashboard-designer").getAttribute("data-dashboard-id");
    }

    /**
     * 门户设计器：用"菜单 JSON"对话框整体替换当前门户的菜单（D1 写法，测试里快速搭菜单用）。
     * 之后仍需点保存或发布（发布会先保存）。
     */
    static void setPortalMenuJson(com.microsoft.playwright.Page admin, String json) {
        admin.locator("#portal-menu-json").click();
        admin.locator("#portal-menu-json-text textarea").fill(json);
        admin.locator("#portal-menu-json-apply").click();
        admin.locator("#portal-menu-json-dialog").waitFor(new com.microsoft.playwright.Locator.WaitForOptions()
                .setState(com.microsoft.playwright.options.WaitForSelectorState.DETACHED));
    }

    static Playwright createPlaywright() {
        return Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
    }

    static Browser launchBrowser(Playwright playwright) {
        List<String> args = new ArrayList<>(List.of(
                "--no-first-run", "--no-default-browser-check", "--disable-gpu"));
        // 让 performance.memory 给出更细的数字（V2 的内存验收要用）
        args.add("--enable-precise-memory-info");

        BrowserType.LaunchOptions options = new BrowserType.LaunchOptions()
                .setHeadless(true)
                .setArgs(args);
        if (BROWSER != null) {
            if (!Files.isRegularFile(BROWSER)) {
                throw new IllegalStateException("Browser not found: " + BROWSER
                        + ". Pass -Ddbdesk.ui.browser=<chrome executable>.");
            }
            options.setExecutablePath(BROWSER);
        } else {
            // 没有探测到固定路径时，让 Playwright 使用系统 Chrome。
            options.setChannel(System.getProperty("dbdesk.ui.channel", "chrome"));
        }
        return playwright.chromium().launch(options);
    }

    private static Path resolveBrowser() {
        String configured = System.getProperty(BROWSER_PROPERTY);
        if (configured == null || configured.isBlank()) {
            configured = System.getProperty(LEGACY_BROWSER_PROPERTY);
        }
        if (configured != null && !configured.isBlank()) {
            return Paths.get(configured);
        }
        for (Path candidate : defaultCandidates()) {
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static List<Path> defaultCandidates() {
        List<Path> candidates = new ArrayList<>();
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("win")) {
            String programFiles = System.getenv("ProgramFiles");
            String programFilesX86 = System.getenv("ProgramFiles(x86)");
            String localAppData = System.getenv("LOCALAPPDATA");
            if (programFiles != null) {
                candidates.add(Paths.get(programFiles,
                        "Google", "Chrome", "Application", "chrome.exe"));
            }
            if (programFilesX86 != null) {
                candidates.add(Paths.get(programFilesX86,
                        "Google", "Chrome", "Application", "chrome.exe"));
            }
            if (localAppData != null) {
                candidates.add(Paths.get(localAppData,
                        "Google", "Chrome", "Application", "chrome.exe"));
            }
        } else if (os.contains("mac")) {
            candidates.add(Paths.get("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"));
            candidates.add(Paths.get("/Applications/Chromium.app/Contents/MacOS/Chromium"));
        } else {
            candidates.add(Paths.get("/usr/bin/google-chrome"));
            candidates.add(Paths.get("/usr/bin/google-chrome-stable"));
            candidates.add(Paths.get("/usr/bin/chromium"));
            candidates.add(Paths.get("/usr/bin/chromium-browser"));
        }
        return candidates;
    }
}
