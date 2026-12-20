package org.slackerdb.dbdesk.ui;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * D1 端到端：导航里没有数据集/图表；仪表板/门户走真实模型；按仪表板代理取数；发布 → 访问 → 撤销 → 重新发布。
 *
 * <p>dbDesk 以 {@code --dbdesk.data.endpoint} 指向被测 dbserver（与 {@code -Ddbdesk.management.url} 相同）；
 * 代理取数要用的数据服务 {@code sales}（版本 1.0）由本测试在开始时注册、结束时注销。
 * 只在 {@code -Ddbdesk.ui.url} 时运行；{@code portalRecoversAfterRestart} 另需
 * {@code -Ddbdesk.d1.restart=true}，测试开始后 3 分钟内手工重启 dbDesk。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "dbdesk.ui.url", matches = ".+")
@Timeout(value = 240, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class D1PortalTest {

    private static final String BASE = System.getProperty("dbdesk.ui.url", "").replaceAll("/+$", "");

    private Playwright playwright;
    private Browser browser;

    private static final String SALES = "{\"serviceName\":\"sales\",\"serviceVersion\":\"1.0\",\"serviceType\":\"GET\"";

    @BeforeAll
    void launch() throws Exception {
        managementPost("/api/unRegisterService", SALES + "}");
        String registered = managementPost("/api/registerService", SALES
                + ",\"sql\":\"SELECT * FROM (VALUES ('East', 160), ('West', 60)) t(region, amount)\"}");
        assertTrue(registered.contains("\"retCode\":0"), registered);
        playwright = UiTestSupport.createPlaywright();
        browser = UiTestSupport.launchBrowser(playwright);
    }

    @AfterAll
    void close() throws Exception {
        managementPost("/api/unRegisterService", SALES + "}");
        if (browser != null) {
            browser.close();
        }
        if (playwright != null) {
            playwright.close();
        }
    }

    private Page open(String path) {
        Page page = browser.newContext(new Browser.NewContextOptions().setViewportSize(1500, 950)).newPage();
        page.setDefaultTimeout(30_000);
        UiTestSupport.useEnglish(page);
        page.navigate(BASE + path);
        return page;
    }

    private static void waitUntil(String what, long millis, BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        throw new AssertionError("timed out: " + what);
    }

    /** 新建一个仪表板，返回它的 id（从门户页的"仪表板 id"清单里取）。 */
    private String createDashboard(String name) {
        Page page = open("/dashboards");
        page.locator("#dashboard-new").click();
        page.waitForSelector("#dashboard-designer .dd-toolbar");
        page.locator("#dashboard-name input").fill(name);
        page.locator("#dashboard-save").click();
        waitUntil("dashboard saved", 10_000,
                () -> page.locator("#dashboard-status").textContent().contains(name));
        String id = UiTestSupport.openDashboardId(page);
        page.context().close();
        return id;
    }

    @Test
    void navigationHasNoDatasetsOrCharts() {
        Page page = open("/");
        page.waitForSelector("vaadin-side-nav-item[path='dashboards']");
        assertEquals(0, page.locator("vaadin-side-nav-item[path='datasets']").count());
        assertEquals(0, page.locator("vaadin-side-nav-item[path='charts']").count());
        assertEquals(1, page.locator("vaadin-side-nav-item[path='portals']").count());
    }

    @Test
    void proxyForwardsPerDashboardAndRejectsUnknown() throws Exception {
        String id = createDashboard("D1 proxy " + UUID.randomUUID().toString().substring(0, 6));
        HttpClient http = HttpClient.newHttpClient();
        HttpResponse<String> ok = http.send(HttpRequest.newBuilder(
                URI.create(BASE + "/desk/data/" + id + "/1.0/sales")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, ok.statusCode(), ok.body());
        assertTrue(ok.body().contains("\"columnNames\""), ok.body());
        HttpResponse<String> missing = http.send(HttpRequest.newBuilder(
                URI.create(BASE + "/desk/data/no-such-dashboard/1.0/sales")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(404, missing.statusCode());
    }

    @Test
    void publishVisitUnpublishRepublish() {
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        String dashboardId = createDashboard("D1 portal board " + suffix);
        Page admin = open("/portals");
        admin.locator("#portal-new").click();
        waitUntil("portal created", 10_000, () -> admin.locator("#portal-name input").inputValue().length() > 0);
        UiTestSupport.setPortalMenuJson(admin, "[{\"label\":\"Overview\",\"dashboardId\":\"" + dashboardId + "\"},"
                + "{\"label\":\"Sales\",\"children\":[{\"label\":\"Region\",\"children\":["
                + "{\"label\":\"Detail\",\"dashboardId\":\"" + dashboardId + "\"}]}]}]");
        admin.locator("#portal-save").click();
        waitUntil("portal saved", 10_000, () -> admin.locator("#portal-status").textContent().startsWith("Saved"));

        String path = "d1-" + suffix;
        admin.locator("#portal-publish-path input").fill(path);
        admin.locator("#portal-publish").click();
        waitUntil("published", 10_000, () -> admin.locator("#portal-link").isVisible());

        Page portal = open("/p/" + path);
        portal.waitForSelector("#portal-dashboard");
        assertEquals("Overview", portal.locator("#portal-heading").textContent());
        assertTrue(!portal.locator("#portal-dashboard .dd-toolbar").isVisible(), "浏览态不显示组件面板");
        portal.locator("vaadin-side-nav-item:has-text('Detail')").last().click();
        portal.waitForURL("**/p/" + path + "/*");
        waitUntil("third-level menu opened", 10_000,
                () -> "Detail".equals(portal.locator("#portal-heading").textContent()));

        admin.locator("#portal-unpublish").click();
        waitUntil("unpublished", 10_000, () -> !admin.locator("#portal-link").isVisible());
        Page gone = open("/p/" + path);
        gone.waitForSelector("#portal-unpublished");

        admin.locator("#portal-publish-path input").fill(path + "-v2");
        admin.locator("#portal-publish").click();
        waitUntil("republished", 10_000, () -> admin.locator("#portal-link").isVisible());
        open("/p/" + path + "-v2").waitForSelector("#portal-dashboard");
        open("/p/" + path).waitForSelector("#portal-unpublished");
    }

    @Test
    @EnabledIfSystemProperty(named = "dbdesk.d1.restart", matches = "true")
    void portalRecoversAfterRestart() {
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        String dashboardId = createDashboard("D1 restart " + suffix);
        Page admin = open("/portals");
        admin.locator("#portal-new").click();
        waitUntil("portal created", 10_000, () -> admin.locator("#portal-name input").inputValue().length() > 0);
        UiTestSupport.setPortalMenuJson(admin, "[{\"label\":\"Home\",\"dashboardId\":\"" + dashboardId + "\"}]");
        admin.locator("#portal-save").click();
        admin.locator("#portal-publish-path input").fill("restart-" + suffix);
        admin.locator("#portal-publish").click();
        waitUntil("published", 10_000, () -> admin.locator("#portal-link").isVisible());

        Page page = open("/p/restart-" + suffix);
        page.waitForSelector("#portal-dashboard");
        Object first = page.evaluate("() => performance.timeOrigin");
        System.out.println("[D1] portal loaded — restart dbDesk now");
        waitUntil("page reloaded after restart", 180_000, () -> {
            try {
                return !first.equals(page.evaluate("() => performance.timeOrigin"))
                        && page.locator("#portal-dashboard").count() == 1;
            } catch (RuntimeException navigating) {
                return false;
            }
        });
        assertNotEquals(first, page.evaluate("() => performance.timeOrigin"));
    }

    private static String managementPost(String path, String body) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(UiTestSupport.managementUrl() + path))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString()).body();
    }
}
