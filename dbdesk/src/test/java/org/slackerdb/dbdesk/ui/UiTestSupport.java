package org.slackerdb.dbdesk.ui;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Playwright;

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
 *   <li>用系统已装的 Edge（{@code executablePath}），不依赖 Playwright 自带的浏览器版本。</li>
 * </ol>
 */
final class UiTestSupport {

    /** Edge 路径可用 {@code -Ddbdesk.ui.edge=...} 覆盖。 */
    private static final Path EDGE = Paths.get(System.getProperty(
            "dbdesk.ui.edge", "C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe"));

    private UiTestSupport() {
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
        if (Files.isRegularFile(EDGE)) {
            options.setExecutablePath(EDGE);
        } else {
            options.setChannel(System.getProperty("dbdesk.ui.channel", "msedge"));
        }
        return playwright.chromium().launch(options);
    }
}
