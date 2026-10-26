package org.slackerdb.dbdesk.ui;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 应用壳（导航 + 能力驱动菜单 + 健康点）的浏览器验收。
 *
 * <pre>
 *   mvn -Pdbdesk -pl dbdesk test "-Ddbdesk.ui.url=http://127.0.0.1:8090/" "-Dtest=MainLayoutTest"
 * </pre>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "dbdesk.ui.url", matches = ".+")
class MainLayoutTest {

    private static final String BASE = System.getProperty("dbdesk.ui.url").replaceAll("/+$", "");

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
        page = browser.newContext(new Browser.NewContextOptions()
                .setViewportSize(1600, 950)).newPage();
        page.setDefaultTimeout(30_000);
        page.onConsoleMessage(message -> {
            if ("error".equalsIgnoreCase(message.type()) && !message.text().startsWith("Failed to load resource")) {
                consoleErrors.add(message.text());
            }
        });
        page.navigate(BASE + "/sql");
    }

    @Test
    void showsNavigationAndCapabilityDrivenMenu() throws Exception {
        page.waitForSelector("#main-nav", new Page.WaitForSelectorOptions().setTimeout(30_000));
        page.waitForFunction("() => document.querySelector('#health-badge')"
                        + " && document.querySelector('#health-badge').textContent.includes('UP')",
                null, new Page.WaitForFunctionOptions().setTimeout(30_000));

        String nav = page.locator("#main-nav").textContent();
        String health = page.locator("#health-badge").textContent();
        String hint = page.locator("#capability-hint").textContent();

        Files.createDirectories(Paths.get("target"));
        page.screenshot(new Page.ScreenshotOptions()
                .setPath(Paths.get("target", "m1-shell.png")).setFullPage(true));

        System.out.printf("[M1] nav='%s' | health='%s' | hint='%s' | console errors=%d%n",
                nav.replace("\n", " "), health, hint, consoleErrors.size());

        assertTrue(nav.contains("SQL 控制台"), "导航应有 SQL 控制台，实际：" + nav);
        assertTrue(nav.contains("实例与状态"), "导航应有实例与状态，实际：" + nav);
        assertTrue(nav.contains("连接配置"), "导航应有连接配置，实际：" + nav);
        assertTrue(!nav.contains("ETL 调度"), "服务端未声明 ETL 插件时不应渲染 ETL 菜单，实际：" + nav);
        assertTrue(hint.contains("ETL:隐藏"), "顶栏应显示 ETL 的降级结论，实际：" + hint);
        assertTrue(health.contains("UP"), "健康点应来自 /health，实际：" + health);
        assertTrue(consoleErrors.isEmpty(), "浏览器控制台出现 error：" + consoleErrors);
    }

    @Test
    void navigatesBetweenShellPages() throws Exception {
        page.waitForSelector("#main-nav", new Page.WaitForSelectorOptions().setTimeout(30_000));
        // SideNavItem 渲染成 <vaadin-side-nav-item path="…">，不是 <a>
        page.click("#main-nav vaadin-side-nav-item[path='instances']");
        page.waitForSelector("#cap-summary", new Page.WaitForSelectorOptions().setTimeout(30_000));
        assertTrue(page.url().endsWith("/instances"), "应导航到实例页，实际：" + page.url());

        page.click("#main-nav vaadin-side-nav-item[path='connections']");
        page.waitForSelector("#profile-grid", new Page.WaitForSelectorOptions().setTimeout(30_000));
        assertTrue(page.url().endsWith("/connections"), "应导航到连接配置页，实际：" + page.url());
    }
}
