package org.slackerdb.dbdesk.ui;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 数据同步页的浏览器验收，连真实的 dbserver（带 dbsyncer 作业）。
 *
 * <p>{@code dbdesk.dbsyncer.nodes} 列出节点 {@code host:pg端口:管理端口}，逗号分隔：单机给一个；集群给全部节点，
 * 测试用各节点的 {@code /cluster} 找出主节点与成员。{@code dbdesk.dbsyncer.job} 是要操作的作业，
 * {@code dbdesk.dbsyncer.database} 是实例库名。作业会被启动、停止、重新同步：只对测试环境运行。</p>
 * <pre>
 *   java -Ddbdesk.profiles.file=... -jar dbdesk/target/slackerdb-dbdesk-*-standalone.jar --port 8095
 *   mvn -pl dbdesk test -Dtest=DbSyncerViewTest -Ddbdesk.dbsyncer.ui.url=http://127.0.0.1:8095/ \
 *       -Ddbdesk.dbsyncer.nodes=127.0.0.1:15431:15481,127.0.0.1:15432:15482 \
 *       -Ddbdesk.dbsyncer.job=fojob -Ddbdesk.dbsyncer.database=lake
 * </pre>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "dbdesk.dbsyncer.ui.url", matches = ".+")
class DbSyncerViewTest {

    private static final String BASE = System.getProperty("dbdesk.dbsyncer.ui.url").replaceAll("/+$", "");
    private static final String JOB = System.getProperty("dbdesk.dbsyncer.job", "fojob");
    private static final String DATABASE = System.getProperty("dbdesk.dbsyncer.database", "lake");
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    /** 一个节点：host、PG 端口、管理端口，以及它此刻的 /cluster 应答。 */
    private record Node(String host, int pgPort, int managementPort, String cluster) {
        boolean primary() {
            return cluster.contains("\"role\":\"PRIMARY\"") || cluster.contains("\"mode\":\"single\"");
        }

        boolean member() {
            return cluster.contains("\"role\":\"MEMBER\"");
        }
    }

    private Playwright playwright;
    private Browser browser;
    private Page page;
    private final CopyOnWriteArrayList<String> consoleErrors = new CopyOnWriteArrayList<>();

    @BeforeAll
    void launchBrowser() {
        playwright = UiTestSupport.createPlaywright();
        browser = UiTestSupport.launchBrowser(playwright);
    }

    @AfterAll
    void closeBrowser() {
        if (browser != null) {
            browser.close();
        }
        if (playwright != null) {
            playwright.close();
        }
    }

    @BeforeEach
    void openPage() {
        consoleErrors.clear();
        page = browser.newContext(new Browser.NewContextOptions().setViewportSize(1600, 1000)).newPage();
        page.setDefaultTimeout(60_000);
        page.onConsoleMessage(message -> {
            // 与 D4/D5 相同：浏览器对 unload 的权限策略告警不算页面错误
            if ("error".equalsIgnoreCase(message.type())
                    && !message.text().startsWith("Failed to load resource")
                    && !message.text().contains("Permissions policy violation: unload")) {
                consoleErrors.add(message.text());
            }
        });
        // 断言用中文文案；UiTestSupport.useChinese 只认 dbdesk.ui.url，这里按本测试的地址设 cookie
        page.context().addCookies(List.of(
                new com.microsoft.playwright.options.Cookie("dbdesk.lang", "zh-CN").setUrl(BASE)));
        page.navigate(BASE + "/main");
    }

    @Test
    void primaryRunsAndControlsTheJob() {
        Node primary = nodes().stream().filter(Node::primary).findFirst().orElseThrow(
                () -> new AssertionError("no node reports itself as the primary: " + nodes()));
        connect(primary, "ui-sync-primary-" + System.nanoTime());
        openSyncPage();

        waitText("#dbsyncer-node", primary.cluster().contains("\"mode\":\"single\"") ? "单机" : "主节点");
        waitText("#dbsyncer-grid", JOB);
        waitText("#dbsyncer-capability", "个作业");

        // 从停止态开始：运行中的先停
        if (page.locator("#dbsyncer-stop-" + JOB).isEnabled()) {
            page.click("#dbsyncer-stop-" + JOB);
            waitText("#dbsyncer-message", "已停止");
        }
        waitEnabled("#dbsyncer-start-" + JOB);

        page.click("#dbsyncer-start-" + JOB);
        waitText("#dbsyncer-message", "已启动");
        waitText("#dbsyncer-grid", "增量同步中");

        // 点选作业：详情里有表与运行历史
        page.locator("#dbsyncer-grid vaadin-grid-cell-content").filter(
                new com.microsoft.playwright.Locator.FilterOptions().setHasText(JOB)).first().click();
        page.waitForSelector("#dbsyncer-detail", new Page.WaitForSelectorOptions()
                .setState(com.microsoft.playwright.options.WaitForSelectorState.VISIBLE));
        waitText("#dbsyncer-tables", "已完成");
        waitText("#dbsyncer-runs", "运行中");
        String checkpoint = page.locator("#dbsyncer-detail-checkpoint").textContent();
        assertFalse(checkpoint.isBlank() || "—".equals(checkpoint), "a streaming job has a checkpoint");
        boolean postgres = page.locator("#dbsyncer-grid").textContent().contains("(postgres)");
        // GTID 只有 MySQL 有；PostgreSQL 的检查点是 LSN（形如 5/C4748E30）
        assertTrue(postgres == (page.locator("#dbsyncer-detail-gtidSet").count() == 0), "GTID row only for MySQL");
        assertTrue(postgres == (page.locator("#dbsyncer-detail-lastFailedDdl").count() == 0),
                "failed DDL row only for MySQL");
        if (postgres) {
            assertTrue(checkpoint.matches("[0-9A-F]+/[0-9A-F]+"), "PostgreSQL checkpoint is an LSN: " + checkpoint);
        }

        // 点选一行会触发刷新、重建行内按钮。紧接着点"停止"：以前点击指向的是服务端已经换掉的旧按钮，被静默丢弃。
        // 把浏览器发往服务端的请求各延迟 1.5 秒，让"停止"的点击一定晚于刷新到达服务端，问题就必然出现。
        java.util.function.Predicate<String> uidl = url -> url.contains("v-r=uidl");
        page.route(uidl, route -> {
            try {
                Thread.sleep(1_500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            route.resume();
        });
        page.locator("#dbsyncer-grid vaadin-grid-cell-content").filter(
                new com.microsoft.playwright.Locator.FilterOptions().setHasText(JOB)).first().click();
        page.click("#dbsyncer-stop-" + JOB);
        waitText("#dbsyncer-message", "已停止");
        page.unroute(uidl);
        waitEnabled("#dbsyncer-resync-" + JOB);

        // resync 要二次确认；取消不做任何事
        page.click("#dbsyncer-resync-" + JOB);
        page.waitForSelector("#dbsyncer-resync-dialog vaadin-button[slot='cancel-button']");
        String dialog = page.locator("#dbsyncer-resync-dialog").textContent();
        assertTrue(postgres ? dialog.contains("临时多建一个复制槽") && !dialog.contains("FLUSH TABLES")
                : dialog.contains("FLUSH TABLES WITH READ LOCK"), "the resync note matches the source: " + dialog);
        page.click("#dbsyncer-resync-dialog vaadin-button[slot='cancel-button']");
        page.waitForSelector("#dbsyncer-resync-dialog", new Page.WaitForSelectorOptions()
                .setState(com.microsoft.playwright.options.WaitForSelectorState.DETACHED));
        assertTrue(page.locator("#dbsyncer-message").textContent().contains("已停止"), "cancel does nothing");
        page.click("#dbsyncer-resync-" + JOB);
        page.waitForSelector("#dbsyncer-resync-dialog vaadin-button[slot='confirm-button']");
        page.click("#dbsyncer-resync-dialog vaadin-button[slot='confirm-button']");
        waitText("#dbsyncer-message", "重新同步");
        waitText("#dbsyncer-grid", "增量同步中");

        page.click("#dbsyncer-validate");
        waitText("#dbsyncer-message", "配置有效");
        page.screenshot(new Page.ScreenshotOptions().setFullPage(true)
                .setPath(java.nio.file.Paths.get("target", "dbsyncer-view.png")));

        assertTrue(consoleErrors.isEmpty(), "浏览器控制台出现 error：" + consoleErrors);
    }

    @Test
    void memberShowsWhereTheSyncRuns() {
        List<Node> nodes = nodes();
        Node member = nodes.stream().filter(Node::member).findFirst().orElse(null);
        Assumptions.assumeTrue(member != null, "no cluster member among " + nodes);
        Node primary = nodes.stream().filter(Node::primary).findFirst().orElseThrow();
        String primaryNode = between(primary.cluster(), "\"node\":\"", "\"");

        connect(member, "ui-sync-member-" + System.nanoTime());
        openSyncPage();

        waitText("#dbsyncer-node", "集群成员");
        waitText("#dbsyncer-node", primaryNode);
        waitText("#dbsyncer-capability", "primary");
        assertFalse(page.locator("#dbsyncer-grid").isVisible(), "a member has no jobs to show");
        assertFalse(page.locator("#dbsyncer-validate").isVisible());

        assertTrue(consoleErrors.isEmpty(), "浏览器控制台出现 error：" + consoleErrors);
    }

    /**
     * 作业暂停时表格显示"已暂停"和原因，重新同步后恢复。只在给了 {@code dbdesk.dbsyncer.pauseCommand} 时运行：
     * 一条让作业暂停的 shell 命令（例如 PostgreSQL 源表改名），{@code dbdesk.dbsyncer.pauseText} 是原因里应有的文字。
     * 改名之类的变化 resync 之后按新的源表继续（规则仍要选得中它）。
     */
    @Test
    void pausedJobShowsItsReasonAndResyncs() throws Exception {
        String command = System.getProperty("dbdesk.dbsyncer.pauseCommand", "");
        Assumptions.assumeTrue(!command.isBlank(), "dbdesk.dbsyncer.pauseCommand is not set");
        String reason = System.getProperty("dbdesk.dbsyncer.pauseText", "");
        Node primary = nodes().stream().filter(Node::primary).findFirst().orElseThrow();
        connect(primary, "ui-sync-pause-" + System.nanoTime());
        openSyncPage();
        waitText("#dbsyncer-grid", "增量同步中");

        Process process = new ProcessBuilder("sh", "-c", command).inheritIO().start();
        assertTrue(process.waitFor() == 0, "the pause command failed: " + command);
        waitText("#dbsyncer-grid", "已暂停");
        page.locator("#dbsyncer-grid vaadin-grid-cell-content").filter(
                new com.microsoft.playwright.Locator.FilterOptions().setHasText(JOB)).first().click();
        waitText("#dbsyncer-detail-lastError", reason);
        page.screenshot(new Page.ScreenshotOptions().setFullPage(true)
                .setPath(java.nio.file.Paths.get("target", "dbsyncer-view-paused.png")));

        waitEnabled("#dbsyncer-resync-" + JOB);
        page.click("#dbsyncer-resync-" + JOB);
        page.waitForSelector("#dbsyncer-resync-dialog vaadin-button[slot='confirm-button']");
        page.click("#dbsyncer-resync-dialog vaadin-button[slot='confirm-button']");
        waitText("#dbsyncer-grid", "增量同步中");
        assertTrue(consoleErrors.isEmpty(), "浏览器控制台出现 error：" + consoleErrors);
    }

    /**
     * 页面开在成员上时主节点挂掉：本节点接任后，页面自己切到主节点视图并显示续传的作业。
     * 只在给了 {@code dbdesk.dbsyncer.killPrimary} 时运行：一条 shell 命令，{@code %PORT%} 换成主节点的 PG 端口，
     * 例如 {@code kill -9 $(lsof -tiTCP:%PORT% -sTCP:LISTEN)}。只有两个节点时被杀的主节点不会自动回来，测试后手动拉起。
     */
    @Test
    void memberPageFollowsAPrimaryChange() throws Exception {
        String kill = System.getProperty("dbdesk.dbsyncer.killPrimary", "");
        Assumptions.assumeTrue(!kill.isBlank(), "dbdesk.dbsyncer.killPrimary is not set");
        List<Node> nodes = nodes();
        Node member = nodes.stream().filter(Node::member).findFirst().orElse(null);
        Assumptions.assumeTrue(member != null, "no cluster member among " + nodes);
        Node primary = nodes.stream().filter(Node::primary).findFirst().orElseThrow();

        connect(member, "ui-sync-failover-" + System.nanoTime());
        openSyncPage();
        waitText("#dbsyncer-node", "集群成员");

        Process process = new ProcessBuilder("sh", "-c", kill.replace("%PORT%", String.valueOf(primary.pgPort())))
                .inheritIO().start();
        assertTrue(process.waitFor() == 0, "the kill command failed: " + kill);

        page.setDefaultTimeout(120_000);
        waitText("#dbsyncer-node", "集群主节点");
        waitText("#dbsyncer-grid", JOB);
        waitText("#dbsyncer-grid", "增量同步中");
        assertTrue(consoleErrors.isEmpty(), "浏览器控制台出现 error：" + consoleErrors);
    }

    private void openSyncPage() {
        page.waitForFunction("() => { const item = document.querySelector(\"#main-nav vaadin-side-nav-item[path='dbsyncer']\");"
                + " return item && !item.hasAttribute('disabled'); }");
        page.click("#main-nav vaadin-side-nav-item[path='dbsyncer']");
        page.waitForSelector("#dbsyncer-node");
    }

    private void connect(Node node, String alias) {
        page.waitForSelector("#connect-server");
        page.click("#connect-server");
        page.waitForSelector("#connect-alias");
        page.fill("#connect-alias input", alias);
        page.fill("#connect-host input", node.host());
        page.fill("#connect-db-port input", String.valueOf(node.pgPort()));
        page.fill("#connect-mgmt-port input", String.valueOf(node.managementPort()));
        page.fill("#connect-database input", DATABASE);
        page.click("#connect-submit");
        page.waitForFunction("() => document.querySelector('#connection-status')"
                + " && document.querySelector('#connection-status').textContent.includes('" + alias + "')");
    }

    private void waitText(String selector, String text) {
        try {
            page.waitForFunction("([s, t]) => { const e = document.querySelector(s); return e && e.textContent.includes(t); }",
                    List.of(selector, text));
        } catch (com.microsoft.playwright.TimeoutError e) {
            Object shown = page.evaluate("s => { const e = document.querySelector(s); return e ? e.textContent : null; }",
                    selector);
            Object view = page.evaluate("() => { const e = document.querySelector('#dbsyncer-view');"
                    + " return e ? e.innerText : document.body.innerText; }");
            throw new AssertionError(selector + " never contained [" + text + "]; it shows [" + shown
                    + "]; page: " + view, e);
        }
    }

    private void waitEnabled(String selector) {
        page.waitForFunction("s => { const e = document.querySelector(s); return e && !e.hasAttribute('disabled'); }",
                selector);
    }

    private static List<Node> nodes() {
        List<Node> nodes = new ArrayList<>();
        for (String entry : System.getProperty("dbdesk.dbsyncer.nodes", "").split(",")) {
            if (entry.isBlank()) {
                continue;
            }
            String[] parts = entry.trim().split(":");
            int managementPort = Integer.parseInt(parts[2]);
            nodes.add(new Node(parts[0], Integer.parseInt(parts[1]), managementPort,
                    get("http://" + parts[0] + ":" + managementPort + "/cluster")));
        }
        return nodes;
    }

    private static String get(String url) {
        try {
            HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            return response.body().replace(" ", "");
        } catch (Exception e) {
            return "";
        }
    }

    private static String between(String text, String prefix, String suffix) {
        int start = text.indexOf(prefix) + prefix.length();
        return text.substring(start, text.indexOf(suffix, start));
    }
}
