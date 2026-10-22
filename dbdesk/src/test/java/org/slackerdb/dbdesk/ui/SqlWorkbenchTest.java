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
 * SQL 工作台的浏览器验收：编辑器 → 执行 → 结果网格，加上多标签。
 *
 * <pre>
 *   mvn -Pdbdesk -pl dbdesk test "-Ddbdesk.ui.url=http://127.0.0.1:8090/" "-Dtest=SqlWorkbenchTest"
 * </pre>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "dbdesk.ui.url", matches = ".+")
class SqlWorkbenchTest {

    private static final String URL = System.getProperty("dbdesk.ui.url").replaceAll("/+$", "") + "/sql";
    private static final String MANAGEMENT_URL = System.getProperty("dbdesk.management.url", "http://127.0.0.1:8409");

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
                .setViewportSize(1500, 950)).newPage();
        page.setDefaultTimeout(60_000);
        page.onConsoleMessage(message -> {
            if ("error".equalsIgnoreCase(message.type()) && !message.text().startsWith("Failed to load resource")) {
                consoleErrors.add(message.text());
            }
        });
        page.navigate(URL);
    }

    @Test
    void runsQueryAndRendersResult() throws Exception {
        page.waitForSelector("#run-button", new Page.WaitForSelectorOptions().setTimeout(60_000));
        page.click("#run-button");

        page.waitForFunction("() => document.querySelector('#query-status').textContent.includes('条语句')",
                null, new Page.WaitForFunctionOptions().setTimeout(60_000));
        page.waitForSelector("vaadin-grid-cell-content", new Page.WaitForSelectorOptions().setTimeout(60_000));

        String status = page.locator("#query-status").textContent();
        Object rows = page.evaluate("""
                () => {
                  const grid = document.querySelector('#result-grid');
                  const cells = grid ? grid.querySelectorAll('vaadin-grid-cell-content') : [];
                  return cells.length;
                }
                """);

        Files.createDirectories(Paths.get("target"));
        page.screenshot(new Page.ScreenshotOptions()
                .setPath(Paths.get("target", "m1-workbench.png")).setFullPage(true));

        System.out.printf("[M1] workbench status='%s' | rendered cell nodes=%s | console errors=%d%n",
                status, rows, consoleErrors.size());

        assertTrue(status.contains("1 条语句"), "状态行应报告语句数，实际：" + status);
        assertTrue(status.contains("50 行"), "默认 SQL 应返回 50 行，实际：" + status);
        assertTrue(((Number) rows).intValue() > 0, "结果网格应渲染出单元格");
        assertTrue(consoleErrors.isEmpty(), "浏览器控制台出现 error：" + consoleErrors);
    }

    @Test
    void exportsCurrentQueryAsCsv() throws Exception {
        page.waitForSelector("#run-button", new Page.WaitForSelectorOptions().setTimeout(60_000));
        page.click("#run-button");
        page.waitForFunction("() => document.querySelector('#query-status').textContent.includes('条语句')",
                null, new Page.WaitForFunctionOptions().setTimeout(60_000));

        page.click("#export-csv-button");
        page.waitForFunction("() => document.querySelector('#export-status').textContent.startsWith('已导出')",
                null, new Page.WaitForFunctionOptions().setTimeout(60_000));

        String exportStatus = page.locator("#export-status").textContent();
        Object links = page.evaluate("() => document.querySelectorAll('#export-links a').length");
        String downloadText = page.locator("#export-links a").first().textContent();

        // 真正点一次下载，确认服务端把文件给出去了（不只是画了个链接）
        com.microsoft.playwright.Download download =
                page.waitForDownload(() -> page.click("#export-links a"));
        String downloadedName = download.suggestedFilename();

        System.out.printf("[M1] export status='%s' | download links=%s | text='%s' | downloaded='%s'%n",
                exportStatus, links, downloadText, downloadedName);

        assertTrue(exportStatus.contains("已导出 50 行"), "导出应报告行数，实际：" + exportStatus);
        assertTrue(((Number) links).intValue() >= 1, "导出后应出现下载链接");
        assertTrue(downloadText.contains(".csv"), "下载链接应指向 csv 文件，实际：" + downloadText);
        assertTrue(downloadedName.endsWith(".csv"), "浏览器实际下载的应是 csv，实际：" + downloadedName);
        assertTrue(consoleErrors.isEmpty(), "浏览器控制台出现 error：" + consoleErrors);
    }

    @Test
    void lazyLoadsRowsBeyondFirstPage() throws Exception {
        page.waitForSelector("#run-button", new Page.WaitForSelectorOptions().setTimeout(60_000));

        // 直接改编辑器内容（属性 setter 会同步到 CodeMirror 文档）
        page.evaluate("() => { const ed = document.querySelector('sql-editor'); ed.sql = "
                + "'select * from m0_probe limit 5000'; }");
        page.click("#run-button");

        page.waitForFunction("() => document.querySelector('#query-status').textContent.includes('可滚动加载')",
                null, new Page.WaitForFunctionOptions().setTimeout(60_000));
        String status = page.locator("#query-status").textContent();

        // 滚到结果网格底部，逼 DataProvider 取后面的页
        page.evaluate("""
                () => {
                  const grid = document.querySelector('#result-grid');
                  const table = grid.shadowRoot.querySelector('#table');
                  table.scrollTop = table.scrollHeight;
                }
                """);
        page.waitForFunction("""
                () => {
                  const cells = Array.from(document.querySelectorAll('#result-grid vaadin-grid-cell-content'))
                      .map(c => c.textContent.trim())
                      .filter(t => /^\\d+$/.test(t))
                      .map(Number);
                  return cells.some(id => id > 1000);
                }
                """, null, new Page.WaitForFunctionOptions().setTimeout(60_000));

        Object maxId = page.evaluate("""
                () => {
                  const ids = Array.from(document.querySelectorAll('#result-grid vaadin-grid-cell-content'))
                      .map(c => c.textContent.trim())
                      .filter(t => /^\\d+$/.test(t))
                      .map(Number);
                  return ids.length ? Math.max(...ids) : -1;
                }
                """);

        System.out.printf("[M1] lazy paging status='%s' | max visible id=%s%n", status, maxId);

        assertTrue(status.contains("共 5,000 行"), "状态行应报告总行数，实际：" + status);
        assertTrue(((Number) maxId).longValue() > 1000, "滚动后应加载出第一页之外的行，实际最大 id：" + maxId);
        assertTrue(consoleErrors.isEmpty(), "浏览器控制台出现 error：" + consoleErrors);
    }

    @Test
    void localizesErrorToLineAndColumn() throws Exception {
        page.waitForSelector("#run-button", new Page.WaitForSelectorOptions().setTimeout(60_000));
        page.evaluate("() => { document.querySelector('sql-editor').sql = "
                + "'select no_such_column from m0_probe'; }");
        page.click("#run-button");

        page.waitForFunction("() => document.querySelector('#query-status').textContent.includes('第 1 行第 8 列')",
                null, new Page.WaitForFunctionOptions().setTimeout(60_000));
        String status = page.locator("#query-status").textContent();
        Object caret = page.evaluate("""
                () => {
                  const ed = document.querySelector('sql-editor');
                  return ed && ed.view ? ed.view.state.selection.main.head : -1;
                }
                """);

        System.out.printf("[M1] error status='%s' | editor caret=%s%n", status, caret);

        assertTrue(status.contains("第 1 条失败"), "状态行应指出第几条语句失败，实际：" + status);
        assertTrue(status.contains("第 1 行第 8 列"), "状态行应给出出错行列，实际：" + status);
        org.junit.jupiter.api.Assertions.assertEquals(7, ((Number) caret).intValue(),
                "编辑器光标应停在出错列（0-based 偏移 7）");
        assertTrue(consoleErrors.isEmpty(), "浏览器控制台出现 error：" + consoleErrors);
    }

    @Test
    void historyListsAndReinsertsStatement() throws Exception {
        page.waitForSelector("#run-button", new Page.WaitForSelectorOptions().setTimeout(60_000));
        page.click("#run-button");
        page.waitForFunction("() => document.querySelector('#query-status').textContent.includes('条语句')",
                null, new Page.WaitForFunctionOptions().setTimeout(60_000));

        page.click("#history-button");
        page.waitForSelector("#history-insert", new Page.WaitForSelectorOptions().setTimeout(30_000));
        String listText = page.locator("#history-list").textContent();
        page.click("#history-insert");
        page.waitForFunction("() => document.querySelector('sql-editor').sql.includes('m0_probe')",
                null, new Page.WaitForFunctionOptions().setTimeout(30_000));

        System.out.printf("[M1] history list contains select=%s%n", listText.contains("select"));

        assertTrue(listText.contains("select"), "历史列表应包含刚执行的语句，实际：" + listText);
        assertTrue(consoleErrors.isEmpty(), "浏览器控制台出现 error：" + consoleErrors);
    }

    @Test
    void renamesAndClosesTabs() throws Exception {
        page.waitForSelector("#run-button", new Page.WaitForSelectorOptions().setTimeout(60_000));
        page.click("#new-tab-button");
        page.waitForSelector("#run-button-2", new Page.WaitForSelectorOptions().setTimeout(30_000));

        page.click("#rename-tab-button");
        page.waitForSelector("#rename-confirm", new Page.WaitForSelectorOptions().setTimeout(30_000));
        page.fill("#rename-field input", "长查询");
        page.click("#rename-confirm");
        page.waitForFunction("() => Array.from(document.querySelectorAll('vaadin-tabsheet vaadin-tab'))"
                        + ".some(t => t.textContent.includes('长查询'))",
                null, new Page.WaitForFunctionOptions().setTimeout(30_000));

        page.click("#close-tab-button");
        page.waitForFunction("() => document.querySelectorAll('vaadin-tabsheet vaadin-tab').length === 1",
                null, new Page.WaitForFunctionOptions().setTimeout(30_000));

        System.out.printf("[M1] rename+close ok, tabs=%s%n",
                page.evaluate("() => document.querySelectorAll('vaadin-tabsheet vaadin-tab').length"));

        assertTrue(consoleErrors.isEmpty(), "浏览器控制台出现 error：" + consoleErrors);
    }

    @Test
    void showsReconnectBannerWhenSessionIsKilled() throws Exception {
        page.waitForSelector("#run-button", new Page.WaitForSelectorOptions().setTimeout(60_000));
        page.click("#run-button");
        page.waitForFunction("() => document.querySelector('#query-status').textContent.includes('条语句')",
                null, new Page.WaitForFunctionOptions().setTimeout(60_000));

        // 从管理口把控制台自己的 JDBC 会话杀掉（模拟服务端重启/管理员清理）
        try (org.slackerdb.dbdesk.access.http.ManagementClient client =
                     new org.slackerdb.dbdesk.access.http.ManagementClient(MANAGEMENT_URL)) {
            int killed = 0;
            for (org.slackerdb.dbdesk.access.http.SessionInfo session : client.sessions()) {
                String app = session.applicationName();
                if (app != null && app.startsWith("slackerdb-console")) {
                    client.killSession(session.id());
                    killed++;
                }
            }
            System.out.printf("[M1] killed %d console sessions%n", killed);
        }

        page.click("#run-button");
        page.waitForFunction("() => { const row = document.querySelector('#connection-row');"
                        + " return row && row.offsetParent !== null; }",
                null, new Page.WaitForFunctionOptions().setTimeout(30_000));
        String banner = page.locator("#connection-banner").textContent();

        page.click("#reconnect-button");
        page.click("#run-button");
        page.waitForFunction("() => document.querySelector('#query-status').textContent.includes('条语句')",
                null, new Page.WaitForFunctionOptions().setTimeout(30_000));
        page.waitForFunction("() => document.querySelector('#connection-row').offsetParent === null",
                null, new Page.WaitForFunctionOptions().setTimeout(30_000));
        String status = page.locator("#query-status").textContent();

        System.out.printf("[M1] connection banner='%s' | after reconnect status='%s'%n", banner, status);

        assertTrue(banner.contains("连接已断开"), "断开时应显示重连提示，实际：" + banner);
        assertTrue(status.contains("条语句"), "重连后应能继续执行，实际：" + status);
        assertTrue(consoleErrors.isEmpty(), "浏览器控制台出现 error：" + consoleErrors);
    }

    @Test
    void opensMultipleQueryTabsAndRunsIndependently() throws Exception {
        page.waitForSelector("#run-button", new Page.WaitForSelectorOptions().setTimeout(60_000));
        page.click("#new-tab-button");

        page.waitForSelector("#run-button-2", new Page.WaitForSelectorOptions().setTimeout(30_000));
        page.click("#run-button-2");
        page.waitForFunction("() => document.querySelector('#query-status-2').textContent.includes('条语句')",
                null, new Page.WaitForFunctionOptions().setTimeout(60_000));

        String secondStatus = page.locator("#query-status-2").textContent();
        Object tabCount = page.evaluate("""
                () => document.querySelectorAll('vaadin-tabsheet vaadin-tab').length
                """);

        System.out.printf("[M1] tabs=%s | second tab status='%s' | console errors=%d%n",
                tabCount, secondStatus, consoleErrors.size());

        assertTrue(((Number) tabCount).intValue() >= 2, "应有 2 个以上查询标签，实际：" + tabCount);
        assertTrue(secondStatus.contains("50 行"), "第二个标签应独立执行成功，实际：" + secondStatus);
        assertTrue(consoleErrors.isEmpty(), "浏览器控制台出现 error：" + consoleErrors);
    }
}
