package org.slackerdb.dbdesk.ui;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.FilePayload;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 上传控件选错文件时要说明原因（Upload 自己不显示）；之后再选对的文件仍然可用。
 *
 * <p>与 {@link DataServicesViewTest} 用同一套环境：dbserver（pgwire 4409、管理口 8409）和 dbDesk（{@code -Ddbdesk.ui.url}）。
 * 调度器页另需要服务端启用了 scheduler，且至少有一个项目类型（{@code -Ddbdesk.scheduler.ui.url}）。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "dbdesk.ui.url", matches = ".+")
class UploadRejectedTest {

    private static final String BASE = System.getProperty("dbdesk.ui.url", "").replaceAll("/+$", "");

    private Playwright playwright;
    private Browser browser;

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
        UiTestSupport.useChinese(page);
        UiTestSupport.connect(page, "ui-upload-test");
        page.navigate(BASE + path);
        return page;
    }

    private static void choose(Page page, String upload, String name, byte[] content) {
        page.locator(upload + " input[type=file]").setInputFiles(new FilePayload(name, "", content));
    }

    private static void choose(Page page, String upload, String name, String content) {
        choose(page, upload, name, content.getBytes(StandardCharsets.UTF_8));
    }

    private static void waitText(Page page, String selector, String text) {
        page.waitForFunction("([s, t]) => document.querySelector(s)?.textContent.includes(t)",
                new Object[]{selector, text});
    }

    @Test
    void importPage() {
        Page page = open("/import");
        choose(page, "#import-upload", "a.xlsx", "x");
        waitText(page, "#import-status", "a.xlsx 没有上传：只支持 .csv、.txt 文件");
        choose(page, "#import-upload", "A.CSV", "id\n1\n");
        waitText(page, "#import-status", "已上传到暂存目录");
        page.context().close();
    }

    @Test
    void sqlScript() {
        Page page = open("/sql");
        choose(page, "[id^=load-script]", "a.doc", "x");
        waitText(page, "body", "a.doc 没有上传：只支持 .sql、.txt 文件");
        choose(page, "[id^=load-script]", "a.sql", "select 4711");
        waitText(page, "body", "已加载脚本：a.sql");
        page.context().close();
    }

    @Test
    void dataServices() {
        Page page = open("/data-services");
        page.click("#data-service-load");
        choose(page, "#data-service-upload", "a.txt", "x");
        waitText(page, "#data-service-load-status", "a.txt 没有上传：只支持 .service、.json 文件");
        choose(page, "#data-service-upload", "big.json", new byte[21 * 1024 * 1024]);
        waitText(page, "#data-service-load-status", "big.json 没有上传：文件太大");
        page.context().close();
    }

    @Test
    void mcp() {
        Page page = open("/mcp");
        page.locator("[id$=-load]:visible").first().click();
        choose(page, "[id$=-upload]", "a.txt", "x");
        waitText(page, "[id$=-load-status]", "a.txt 没有上传：只支持 .json、.tool、.resource、.service 文件");
        page.context().close();
    }

    @Test
    @EnabledIfSystemProperty(named = "dbdesk.scheduler.ui.url", matches = ".+")
    void schedulerTemplate() throws IOException {
        Page page = open("/scheduler");
        page.click("#template-button");
        choose(page, "#tpl-import-zip", "a.rar", "x");
        waitText(page, "#tpl-result", "a.rar 没有上传：只支持 .zip 文件");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("ui-upload-test.txt"));
            zip.write('x');
        }
        choose(page, "#tpl-import-zip", "A.ZIP", bytes.toByteArray());
        waitText(page, "#tpl-result", "已导入");
        page.context().close();
    }
}
