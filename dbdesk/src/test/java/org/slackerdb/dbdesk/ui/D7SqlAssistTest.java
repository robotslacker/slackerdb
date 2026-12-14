package org.slackerdb.dbdesk.ui;

import com.microsoft.playwright.APIResponse;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.RequestOptions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * D7 验收：SQL 控制台的补全与格式化（真实浏览器 + 真实 slackerdb）。
 *
 * <p>前提同 {@link SqlConsoleTest}：{@code -Ddbdesk.ui.url}、{@code -Ddbdesk.it.url}（pgwire）、
 * {@code -Ddbdesk.management.url}。服务端有没有 {@code autocomplete} 扩展两种情况都能跑：
 * 有 → 补全来源是 extension、格式化把关键字转大写；没有 → 来源是 catalog、格式化按钮置灰、接口回 422。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "dbdesk.ui.url", matches = ".+")
class D7SqlAssistTest {

    private static final String BASE = System.getProperty("dbdesk.ui.url").replaceAll("/+$", "");
    private static final String JDBC_URL = System.getProperty("dbdesk.it.url", "jdbc:postgresql://127.0.0.1:4409/m0");
    private static final Path SHOTS = Path.of("target", "d7");

    private Playwright playwright;
    private Browser browser;
    private Page page;
    private final CopyOnWriteArrayList<String> consoleErrors = new CopyOnWriteArrayList<>();

    @BeforeAll
    void setUp() {
        playwright = UiTestSupport.createPlaywright();
        browser = UiTestSupport.launchBrowser(playwright);
        page = browser.newContext(new Browser.NewContextOptions().setViewportSize(1500, 950)).newPage();
        page.setDefaultTimeout(60_000);
        page.onConsoleMessage(message -> {
            if ("error".equalsIgnoreCase(message.type()) && !message.text().startsWith("Failed to load resource")
                    && !message.text().startsWith("Permissions policy violation: unload")) {
                consoleErrors.add(message.text());
            }
        });
        // 语言在会话第一次请求时定下来（之后缓存在会话里）：cookie 要在 connect() 打开页面之前设好，
        // 否则跟随 profile 里存的语言（别的用例可能把它留成中文）
        UiTestSupport.useEnglish(page);
        connect();
        page.navigate(BASE + "/sql");
        page.waitForSelector("#run-button");
        setSql("create schema if not exists d7;\n"
                + "create or replace table d7.orders(order_id int, amount double, status varchar);\n"
                + "create or replace table d7.customers(customer_id int, region varchar);");
        page.click("#run-button");
        page.waitForFunction("() => !document.querySelector('#run-button').hasAttribute('disabled')"
                + " && document.querySelector('#query-status').textContent.includes('statement(s)')");
        String status = page.locator("#query-status").textContent();
        assertTrue(status.startsWith("3 statement(s)") && !status.contains("failed"), status);
    }

    @AfterAll
    void tearDown() {
        if (browser != null) {
            browser.close();
        }
        if (playwright != null) {
            playwright.close();
        }
    }

    @Test
    void aliasDotListsThatTablesColumnsAndAcceptInserts() {
        typeAtEnd("select * from d7.orders o where o.", "");
        page.keyboard().press("Control+Space");
        String options = completionLabels();
        assertTrue(options.startsWith("order_id,amount,status"), options);
        page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("alias-columns.png")));
        // 候选框贴着光标（shadow DOM + Vaadin 布局里 position:fixed 曾经偏到编辑器外面）
        @SuppressWarnings("unchecked")
        Map<String, Object> gap = (Map<String, Object>) page.evaluate("() => { const ed = document.querySelector('sql-editor');"
                + " const c = ed.view.coordsAtPos(ed.view.state.selection.main.head);"
                + " const t = ed.shadowRoot.querySelector('.cm-tooltip-autocomplete').getBoundingClientRect();"
                + " return { dx: Math.round(t.left - c.left), dy: Math.round(t.top - c.bottom) }; }");
        System.out.println("D7 tooltip offset from caret: " + gap);
        assertTrue(Math.abs(((Number) gap.get("dx")).doubleValue()) < 80 && Math.abs(((Number) gap.get("dy")).doubleValue()) < 30,
                "completion popup should sit at the caret: " + gap);

        page.keyboard().type("am");
        page.waitForFunction("() => [...document.querySelector('sql-editor').shadowRoot"
                + ".querySelectorAll('.cm-completionLabel')].map(e => e.textContent).join(',') === 'amount'");
        page.keyboard().press("Enter");
        assertEquals("select * from d7.orders o where o.amount", editorText());
        assertTrue(consoleErrors.isEmpty(), consoleErrors.toString());
    }

    @Test
    void schemaDotCompletesWhileTypingAndOnlyItsTables() {
        typeAtEnd("select * from ", "d7.");
        String options = completionLabels();
        assertEquals("customers,orders", options, "auto-triggered after the dot, schema-filtered");
    }

    @Test
    void popupNearTheBottomEdgeIsNotClipped() {
        typeAtEnd("-- 1\n-- 2\n-- 3\n-- 4\n-- 5\n-- 6\n-- 7\n-- 8\n-- 9\nselect * from d7.orders o where o.", "");
        page.keyboard().press("Control+Space");
        completionLabels();
        // 候选框的中心点能"点得到"它自己：没有被编辑器下沿裁掉、也没被工具栏盖住
        Object hit = page.evaluate("() => { const root = document.querySelector('sql-editor').shadowRoot;"
                + " const t = root.querySelector('.cm-tooltip-autocomplete'); const r = t.getBoundingClientRect();"
                + " const ed = document.querySelector('sql-editor').getBoundingClientRect();"
                + " const e = root.elementFromPoint(r.left + 20, r.bottom - 5);"
                + " return { below: r.bottom > ed.bottom, ownsPoint: !!(e && t.contains(e)) }; }");
        System.out.println("D7 bottom popup: " + hit);
        page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("popup-bottom.png")));
        assertEquals(Map.of("below", true, "ownsPoint", true), hit);
        page.keyboard().press("Escape");
    }

    @Test
    void columnsOfTheStatementsTablesComeFirst() {
        typeAtEnd("select ", "");
        page.keyboard().type(" from d7.customers");
        page.evaluate("() => { const v = document.querySelector('sql-editor').view;"
                + " v.dispatch({ selection: { anchor: 'select '.length } }); v.focus(); }");
        page.keyboard().type("re");
        String options = completionLabels();
        assertTrue(options.startsWith("region"), options);
        String source = (String) page.evaluate("() => document.querySelector('sql-editor').lastCompletionSource");
        assertTrue(source.equals("extension") || source.equals("catalog"), source);
        System.out.println("D7 completion source: " + source);
    }

    @Test
    void formatFollowsTheServerExtension() {
        setSql("select a,b from d7.orders where amount>1 and status='x'");
        page.waitForFunction("() => document.querySelector('#format-button').title !== undefined");
        // 探测在后台：等按钮状态稳定（可用 or 置灰并带说明）
        page.waitForTimeout(1500);
        boolean enabled = page.locator("#format-button").isEnabled();
        String key = (String) page.evaluate("() => document.querySelector('sql-editor').assistKey");
        APIResponse response = page.request().post(BASE + "/desk/sql/format", RequestOptions.create()
                .setHeader("Content-Type", "application/json")
                .setData(Map.of("key", key, "text", "select 1", "lang", "en")));
        if (enabled) {
            assertEquals(200, response.status(), response.text());
            page.click("#format-button");
            page.waitForFunction("() => document.querySelector('sql-editor').sql.startsWith('SELECT')");
            page.waitForFunction("() => document.querySelector('#query-status').textContent.includes('Formatted')");
            System.out.println("D7 formatted:\n" + editorText());
        } else {
            assertEquals(422, response.status());
            assertTrue(response.text().contains("autocomplete"), response.text());
            System.out.println("D7 format unavailable (server has no autocomplete extension): " + response.text());
        }
        page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("format.png")));
    }

    @Test
    void unknownKeyDegradesToEmptyCompletion() {
        APIResponse response = page.request().post(BASE + "/desk/sql/complete", RequestOptions.create()
                .setHeader("Content-Type", "application/json")
                .setData(Map.of("key", "nope", "text", "select ", "cursor", 7)));
        assertEquals(200, response.status());
        assertTrue(response.text().contains("\"source\":\"error\""), response.text());
    }

    // ------------------------------------------------------------ helpers

    private void setSql(String sql) {
        page.evaluate("s => { document.querySelector('sql-editor').sql = s; }", sql);
    }

    private String editorText() {
        return (String) page.evaluate("() => document.querySelector('sql-editor').sql");
    }

    /** 放好文本、光标移到末尾，再逐键输入 {@code typed}（触发 CodeMirror 的自动补全）。 */
    private void typeAtEnd(String text, String typed) {
        page.keyboard().press("Escape");
        setSql(text);
        page.evaluate("() => { const v = document.querySelector('sql-editor').view;"
                + " v.dispatch({ selection: { anchor: v.state.doc.length }, scrollIntoView: true }); v.focus(); }");
        if (!typed.isEmpty()) {
            page.keyboard().type(typed, new com.microsoft.playwright.Keyboard.TypeOptions().setDelay(40));
        }
    }

    private String completionLabels() {
        page.waitForSelector("sql-editor .cm-tooltip-autocomplete .cm-completionLabel");
        page.waitForTimeout(300);
        return (String) page.evaluate("() => [...document.querySelector('sql-editor').shadowRoot"
                + ".querySelectorAll('.cm-tooltip-autocomplete .cm-completionLabel')].map(e => e.textContent).join(',')");
    }

    private void connect() {
        page.navigate(BASE + "/main");
        page.waitForSelector("#connect-server");
        page.click("#connect-server");
        page.waitForSelector("#connect-alias");
        String rest = JDBC_URL.substring("jdbc:postgresql://".length()).replaceAll("\\?.*$", "");
        int slash = rest.indexOf('/');
        String hostPort = rest.substring(0, slash);
        int colon = hostPort.lastIndexOf(':');
        String management = System.getProperty("dbdesk.management.url", "http://127.0.0.1:8409");
        page.fill("#connect-alias input", "ui-d7-test");
        page.fill("#connect-host input", hostPort.substring(0, colon));
        page.fill("#connect-db-port input", hostPort.substring(colon + 1));
        page.fill("#connect-mgmt-port input", management.substring(management.lastIndexOf(':') + 1).replaceAll("/.*$", ""));
        page.fill("#connect-database input", rest.substring(slash + 1));
        page.click("#connect-submit");
        page.waitForFunction("() => document.querySelector('#connection-status')"
                + " && document.querySelector('#connection-status').textContent.includes('ui-d7-test')");
    }
}
