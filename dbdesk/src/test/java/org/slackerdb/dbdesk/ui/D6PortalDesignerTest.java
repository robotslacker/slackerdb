package org.slackerdb.dbdesk.ui;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * D6 验收：门户设计器（docs/DBDESK-PRACTICAL-PLAN.md 4.7）——只用菜单树设计器（按钮、拖放、表单，不写 JSON）
 * 搭出三级菜单门户，走完预览 → 发布 → 访问 → 撤销 → 重新发布 → 删除的全流程。
 *
 * <p>前提同 D2：样例服务已注册。只在 {@code -Ddbdesk.ui.url} 时运行；截图写到 {@code -Ddbdesk.d6.out}（缺省 target/d6）。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "dbdesk.ui.url", matches = ".+")
@Timeout(value = 300, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class D6PortalDesignerTest {

    private static final String BASE = System.getProperty("dbdesk.ui.url", "").replaceAll("/+$", "");
    private static final Path OUT = Path.of(System.getProperty("dbdesk.d6.out", "target/d6"));

    private Playwright playwright;
    private Browser browser;
    private final List<String> consoleErrors = new CopyOnWriteArrayList<>();

    @BeforeAll
    void launch() {
        playwright = UiTestSupport.createPlaywright();
        browser = UiTestSupport.launchBrowser(playwright);
    }

    @AfterAll
    void close() {
        if (browser != null) {
            browser.close();
        }
        if (playwright != null) {
            playwright.close();
        }
    }

    private Page open(String path) {
        Page page = browser.newContext(new Browser.NewContextOptions().setViewportSize(1600, 1000)).newPage();
        page.setDefaultTimeout(30_000);
        UiTestSupport.useEnglish(page);
        page.onConsoleMessage(message -> {
            if ("error".equalsIgnoreCase(message.type()) && !message.text().startsWith("Failed to load resource")
                    && !message.text().contains("Permissions policy violation: unload")) {
                consoleErrors.add(message.text());
            }
        });
        page.navigate(BASE + path);
        return page;
    }

    private static void waitUntil(String what, long millis, BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (condition.getAsBoolean()) {
                    return;
                }
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException ignored) {
                // 重绘中
            }
        }
        throw new AssertionError("timed out: " + what);
    }

    /** 建一个仪表板（一个 KPI），返回 id。 */
    private String createDashboard(String name, String service, String field) {
        Page page = open("/dashboards");
        page.locator("#dashboard-new").click();
        page.waitForSelector("#dashboard-designer .dd-toolbar");
        page.locator("#dashboard-name input").fill(name);
        page.locator("#dashboard-json").click();
        page.locator("#dashboard-json-text textarea").fill("[{\"id\":\"k\",\"type\":\"kpi\",\"title\":\"" + name
                + "\",\"layout\":{\"x\":0,\"y\":0,\"w\":4,\"h\":2},\"source\":{\"service\":\"" + service
                + "\",\"version\":\"1.0\"},\"mapping\":{\"value\":\"" + field + "\"}}]");
        page.locator("#dashboard-json-apply").click();
        page.locator("#dashboard-save").click();
        waitUntil("dashboard saved", 10_000, () -> page.locator("#dashboard-dirty").textContent().isBlank()
                && page.locator("#dashboard-status").textContent().contains(name));
        String id = UiTestSupport.openDashboardId(page);
        page.context().close();
        return id;
    }

    private static Locator row(Page page, String menuId) {
        return page.locator("#portal-menu-tree [data-menu-id=" + menuId + "]");
    }

    private static void select(Page page, String menuId) {
        row(page, menuId).click();
        waitUntil("menu item " + menuId + " selected", 5_000,
                () -> page.locator("#portal-node-label input").isEnabled()
                        && page.locator("#portal-node-label input").inputValue().equals(row(page, menuId).innerText().strip()));
    }

    private static void rename(Page page, String label) {
        page.locator("#portal-node-label input").fill(label);
        page.locator("#portal-node-label input").press("Tab");
    }

    /** Vaadin ComboBox：输入过滤后点选，确认值出现在输入框里；过滤结果刷新时点击可能落空，最多重试 3 次。 */
    private static void pickDashboard(Page page, String dashboardName) {
        Locator input = page.locator("#portal-node-dashboard input");
        for (int attempt = 0; attempt < 3; attempt++) {
            input.click();
            input.fill(dashboardName);
            Locator item = page.locator("vaadin-combo-box-item:visible")
                    .filter(new Locator.FilterOptions().setHasText(dashboardName)).first();
            item.waitFor();
            page.waitForTimeout(150);
            item.click();
            try {
                waitUntil("dashboard picked", 3_000, () -> input.inputValue().equals(dashboardName));
                return;
            } catch (AssertionError retry) {
                input.press("Escape");
            }
        }
        throw new AssertionError("could not pick " + dashboardName);
    }

    /** 当前菜单（含未保存的改动）的结构：从"菜单 JSON"对话框读出，写成 Overview,Sales(Region(Detail))。 */
    private static String shape(Page page) {
        page.locator("#portal-menu-json").click();
        String json = page.locator("#portal-menu-json-text textarea").inputValue();
        page.locator("#portal-menu-json-dialog vaadin-button:has-text('Cancel')").click();
        page.locator("#portal-menu-json-dialog").waitFor(new Locator.WaitForOptions()
                .setState(com.microsoft.playwright.options.WaitForSelectorState.DETACHED));
        return shape(JsonParser.parseString(json).getAsJsonArray());
    }

    private static String shape(JsonArray items) {
        List<String> parts = new ArrayList<>();
        for (JsonElement element : items) {
            JsonObject item = element.getAsJsonObject();
            String label = item.get("label").getAsString();
            parts.add(item.has("children") ? label + "(" + shape(item.getAsJsonArray("children")) + ")" : label);
        }
        return String.join(",", parts);
    }

    private static String problems(Page page) {
        return page.locator("#portal-problems").innerText();
    }

    private static boolean dirty(Page page) {
        return !page.locator("#portal-dirty").textContent().isBlank();
    }

    @Test
    void buildPublishVisitUnpublishRepublishWithTheDesigner() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        String overviewBoard = "D6 overview " + suffix;
        String detailBoard = "D6 detail " + suffix;
        createDashboard(overviewBoard, "desk_kpi", "revenue");
        createDashboard(detailBoard, "desk_products", "qty");

        consoleErrors.clear();
        Page admin = open("/portals");
        admin.locator("#portal-new").click();
        waitUntil("portal created", 10_000, () -> admin.locator("#portal-name input").inputValue().length() > 0);
        String portalName = "D6 portal " + suffix;
        admin.locator("#portal-name input").fill(portalName);
        admin.locator("#portal-page-title input").fill("D6 门户");
        admin.locator("#portal-page-title input").press("Tab");
        waitUntil("dirty after rename", 5_000, () -> dirty(admin));
        assertTrue(problems(admin).contains("menu is empty"), problems(admin));

        // 1. 三级菜单：Sales → Region → 页面（选仪表板后菜单名默认取仪表板名，再改名为 Detail）
        admin.locator("#portal-add-group").click();
        waitUntil("m1", 5_000, () -> row(admin, "m1").isVisible());
        rename(admin, "Sales");
        waitUntil("Sales", 5_000, () -> row(admin, "m1").innerText().contains("Sales"));
        assertTrue(problems(admin).contains("Sales: empty group"), problems(admin));
        admin.locator("#portal-add-group").click(); // Sales 选中：加在 Sales 里面
        waitUntil("m2", 5_000, () -> row(admin, "m2").isVisible());
        rename(admin, "Region");
        admin.locator("#portal-add-page").click(); // Region 选中：加在 Region 里面
        waitUntil("m3", 5_000, () -> row(admin, "m3").isVisible());
        assertTrue(admin.locator("#portal-node-hint").innerText().contains("level 3"), admin.locator("#portal-node-hint").innerText());
        assertTrue(problems(admin).contains("New page: no dashboard"), problems(admin));
        pickDashboard(admin, detailBoard);
        waitUntil("label from dashboard", 5_000, () -> row(admin, "m3").innerText().contains(detailBoard)
                && admin.locator("#portal-node-label input").inputValue().equals(detailBoard));
        rename(admin, "Detail");
        waitUntil("Detail", 5_000, () -> row(admin, "m3").innerText().contains("Detail"));

        // 2. 顶层页面：选中 Detail 时添加 → 在 Detail 后面；升两级到顶层、上移到最前
        admin.locator("#portal-add-page").click();
        waitUntil("m4", 5_000, () -> row(admin, "m4").isVisible());
        pickDashboard(admin, overviewBoard);
        waitUntil("label from dashboard", 5_000, () -> row(admin, "m4").innerText().contains(overviewBoard)
                && admin.locator("#portal-node-label input").inputValue().equals(overviewBoard));
        rename(admin, "Overview");
        waitUntil("Overview", 5_000, () -> row(admin, "m4").innerText().contains("Overview"));
        assertEquals("Sales(Region(Detail,Overview))", shape(admin));
        admin.locator("#portal-node-outdent").click();
        admin.locator("#portal-node-outdent").click();
        waitUntil("Overview at top level", 5_000, () -> shape(admin).equals("Sales(Region(Detail)),Overview"));
        admin.locator("#portal-node-up").click();
        waitUntil("Overview first", 5_000, () -> shape(admin).equals("Overview,Sales(Region(Detail))"));

        // 3. 拖放：把 Overview 拖到 Region 分组上 → 进入分组；再用降级/升级按钮恢复
        row(admin, "m4").dragTo(row(admin, "m2"));
        waitUntil("dropped into Region", 5_000, () -> shape(admin).equals("Sales(Region(Detail,Overview))"));
        select(admin, "m4");
        admin.locator("#portal-node-outdent").click();
        admin.locator("#portal-node-outdent").click();
        admin.locator("#portal-node-up").click();
        waitUntil("restored", 5_000, () -> shape(admin).equals("Overview,Sales(Region(Detail))"));
        // 降级只能进入上方的分组；Overview 上方没有同级分组：不变
        select(admin, "m4");
        admin.locator("#portal-node-indent").click();
        assertEquals("Overview,Sales(Region(Detail))", shape(admin));

        assertEquals("", problems(admin).strip(), "no warnings left");
        assertTrue(dirty(admin));

        // 4. 未保存时切换门户：先确认；取消后仍是未保存
        admin.locator("#portal-new").click();
        admin.locator("#portal-discard-cancel").click();
        assertTrue(dirty(admin));
        assertEquals(portalName, admin.locator("#portal-name input").inputValue());
        admin.locator("#portal-save").click();
        waitUntil("saved", 10_000, () -> !dirty(admin) && admin.locator("#portal-status").textContent().startsWith("Saved"));
        Files.createDirectories(OUT);
        select(admin, "m3");
        admin.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("designer.png")));

        // 5. 预览：按已保存版本、未发布也能看，转到第一个页面
        String previewHref = admin.locator("#portal-preview").getAttribute("href");
        Page preview = open("/" + previewHref);
        preview.waitForSelector("#portal-dashboard");
        assertTrue(preview.locator("#portal-preview-banner").innerText().contains("not published"));
        assertEquals("Overview", preview.locator("#portal-heading").textContent());
        assertTrue(preview.url().endsWith("/m4"), preview.url());
        preview.context().close();

        // 6. 发布（地址可复制），访问：默认页高亮，三级菜单可点
        String path = "d6-" + suffix;
        admin.locator("#portal-publish-path input").fill(path);
        admin.locator("#portal-publish").click();
        waitUntil("published", 10_000, () -> admin.locator("#portal-link").isVisible());
        admin.locator("#portal-copy").click();
        waitUntil("copied", 5_000, () -> admin.locator("#portal-status").textContent().contains("/p/" + path));

        Page portal = open("/p/" + path);
        portal.waitForSelector("#portal-dashboard");
        assertTrue(portal.url().endsWith("/p/" + path + "/m4"), "forwarded to the first page: " + portal.url());
        assertEquals("D6 门户", portal.title());
        assertEquals("Overview", portal.locator("#portal-heading").textContent());
        assertTrue(portal.locator("vaadin-side-nav-item[current]").first().innerText().contains("Overview"), "current item highlighted");
        assertFalse(portal.locator("#portal-preview-banner").isVisible());
        portal.locator("vaadin-side-nav-item[data-menu-id=m3]").click();
        waitUntil("third level opened", 10_000, () -> "Detail".equals(portal.locator("#portal-heading").textContent()));
        portal.waitForSelector("#portal-dashboard [data-widget-id=k]");
        Files.createDirectories(OUT);
        portal.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("portal.png")));

        // 7. 撤销 → 原地址失效，预览仍可用；重新发布到新地址
        admin.locator("#portal-unpublish").click();
        waitUntil("unpublished", 10_000, () -> !admin.locator("#portal-link").isVisible());
        open("/p/" + path).waitForSelector("#portal-unpublished");
        open("/" + previewHref).waitForSelector("#portal-dashboard");
        admin.locator("#portal-publish-path input").fill(path + "-v2");
        // 有未保存的改动时发布会先保存
        select(admin, "m3");
        rename(admin, "Detail v2");
        waitUntil("dirty", 5_000, () -> dirty(admin));
        admin.locator("#portal-publish").click();
        waitUntil("republished", 10_000, () -> admin.locator("#portal-link").isVisible() && !dirty(admin));
        Page again = open("/p/" + path + "-v2/m3");
        again.waitForSelector("#portal-dashboard");
        assertEquals("Detail v2", again.locator("#portal-heading").textContent(), "publish saved pending edits");
        open("/p/" + path).waitForSelector("#portal-unpublished");

        // 8. 删除被引用的仪表板：确认框列出门户；删除后设计器与运行页都提示
        Page boards = open("/dashboards");
        UiTestSupport.filterGrid(boards, "dashboard-filter", "dashboard-list", detailBoard);
        boards.locator("vaadin-grid-cell-content").filter(new Locator.FilterOptions().setHasText(detailBoard)).first().click();
        boards.waitForSelector("#dashboard-designer .dd-toolbar");
        boards.locator("#dashboard-delete").click();
        assertTrue(boards.locator("#dashboard-delete-body").innerText().contains(portalName),
                boards.locator("#dashboard-delete-body").innerText());
        boards.locator("#dashboard-delete-confirm").click();
        waitUntil("dashboard deleted", 10_000, () -> boards.locator("#dashboard-status").textContent().contains("Deleted"));
        Page gone = open("/p/" + path + "-v2/m3");
        gone.waitForSelector("#portal-content");
        waitUntil("missing dashboard message", 5_000,
                () -> gone.locator("#portal-content").innerText().contains("no longer exists"));

        Page reopened = open("/portals");
        UiTestSupport.filterGrid(reopened, "portal-filter", "portal-list", portalName);
        reopened.locator("vaadin-grid-cell-content").filter(new Locator.FilterOptions().setHasText(portalName)).first().click();
        waitUntil("problem shown", 10_000, () -> problems(reopened).contains("Detail v2: its dashboard has been deleted"));

        // 9. 删除门户：确认后地址失效
        reopened.locator("#portal-delete").click();
        assertTrue(reopened.locator("#portal-delete-dialog").innerText().contains("/p/" + path + "-v2"));
        reopened.locator("#portal-delete-confirm").click();
        waitUntil("portal deleted", 10_000, () -> reopened.locator("#portal-status").textContent().contains("Deleted"));
        open("/p/" + path + "-v2").waitForSelector("#portal-unpublished");
        assertTrue(consoleErrors.isEmpty(), "console errors: " + consoleErrors);
    }
}
