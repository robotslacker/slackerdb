package org.slackerdb.installer.internal.flow;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.installer.AdminAccountPage;
import org.slackerdb.installer.FinishPage;
import org.slackerdb.installer.InstallPage;
import org.slackerdb.installer.InstallerApp;
import org.slackerdb.installer.InstallerPage;
import org.slackerdb.installer.Language;
import org.slackerdb.installer.LicensePage;
import org.slackerdb.installer.NodesPage;
import org.slackerdb.installer.Result;
import org.slackerdb.installer.SummaryPage;
import org.slackerdb.installer.SystemCheckPage;
import org.slackerdb.installer.WelcomePage;
import org.slackerdb.installer.fulldemo.FullDemoInstaller;
import org.slackerdb.installer.internal.Launcher;
import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.target.Platform;
import org.slackerdb.installer.testing.TempDirTarget;
import org.slackerdb.installer.testing.TestPayloads;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Web 向导背后的页面流程（不启动浏览器）：翻页、校验、可见性、回退、加载响应文件后快进、后台安装。 */
class PageFlowTest {

    @TempDir
    Path tmp;
    PageFlow flow;
    final List<String> questions = new ArrayList<>();
    boolean answer = true;

    @AfterEach
    void resetLanguage() {
        I18n.setLanguage(Language.ZH);
    }

    @BeforeEach
    void setUp() throws Exception {
        I18n.setLanguage(Language.ZH);
        Path home = TestPayloads.builder(Files.createDirectories(tmp.resolve("pkg")))
                .common("docs/readme.txt", "docs")
                .platform("linux-x64", "bin/demo", "#!/bin/sh\n").build();
        TempDirTarget local = new TempDirTarget("local");
        var rt = Launcher.runtime(InstallerApp.create(FullDemoInstaller.class), home)
                .logsDir(tmp.resolve("logs")).localPlatform(Platform.LINUX_X64)
                .connector((node, d) -> local).build();
        flow = new PageFlow(InstallerApp.create(FullDemoInstaller.class), rt, new Interaction() {
            @Override
            public boolean confirm(String message) {
                questions.add(message);
                return answer;
            }

            @Override
            public void message(InstallerPage page, Result.Level level, String message) {
                flow.status(page).message(Result.info(message));
            }
        }, false);
        flow.start();
    }

    private String root(String sub) {
        return tmp.resolve("root").resolve(sub).toString();
    }

    @Test
    void walksThePages() throws Exception {
        assertInstanceOf(WelcomePage.class, flow.currentPage());
        assertFalse(flow.currentPage().getButton(InstallerPage.Button.PREV).visible(), "欢迎页没有上一步");
        assertTrue(flow.next());
        assertInstanceOf(LicensePage.class, flow.currentPage());

        assertFalse(flow.next(), "没接受协议不能继续");
        assertTrue(flow.status(flow.currentPage()).fieldErrors().containsKey(LicensePage.ACCEPTED));
        flow.vars().set(LicensePage.ACCEPTED, true);
        assertTrue(flow.next());
        assertEquals("安装须知", flow.currentPage().getTitle());
        assertTrue(flow.prev());
        assertInstanceOf(LicensePage.class, flow.currentPage());
        assertTrue(flow.next());
        assertTrue(flow.next());
        assertEquals("部署方式", flow.currentPage().getTitle());
        assertTrue(flow.next());
        assertInstanceOf(NodesPage.class, flow.currentPage(), "单机也可以选节点");
        assertEquals(java.util.List.of("local"), flow.nodes(), "缺省只有本机");
        assertEquals(java.util.List.of(NodesPage.NODES), visibleFields(), "只有本机时不需要 SSH 登录");
        flow.vars().set(NodesPage.NODES, java.util.List.of("local", "n1"));
        assertEquals(java.util.List.of(NodesPage.NODES), visibleFields(), "登录填在每个节点里");
        flow.vars().set(NodesPage.SSH_USER, "ops");
        assertTrue(visibleFields().contains(NodesPage.SSH_USER), "响应文件写了共用登录时才显示");
        assertEquals("ops", flow.nodeList().get(1).user());
        flow.vars().set(NodesPage.SSH_USER, null);
        flow.vars().set(NodesPage.NODES, java.util.List.of("local"));
        assertTrue(flow.next());
        assertEquals("程序目录", flow.currentPage().getTitle());

        flow.vars().set("install.dir", root("demo"));
        assertTrue(flow.next());
        assertTrue(questions.getFirst().contains("以 root 运行"), "WARN 要先确认");
        assertEquals("安装类型", flow.currentPage().getTitle());
        assertTrue(flow.next());
        assertEquals("数据目录", flow.currentPage().getTitle(), "典型安装跳过组件页");
        flow.vars().set("data.dir", root("data"));
        assertTrue(flow.next());
        assertInstanceOf(AdminAccountPage.class, flow.currentPage());
        flow.vars().set("admin.password", "secret123");
        flow.vars().set("admin.passwordConfirm", "different");
        assertFalse(flow.next());
        assertTrue(flow.status(flow.currentPage()).fieldErrors().containsKey("admin.passwordConfirm"));
        flow.vars().set("admin.passwordConfirm", "secret123");
        assertTrue(flow.next());
        assertEquals("服务设置", flow.currentPage().getTitle());
        assertTrue(flow.next());
        assertEquals("服务", flow.currentPage().getTitle());
        assertTrue(flow.next());
        assertInstanceOf(SystemCheckPage.class, flow.currentPage());
        assertTrue(flow.checkReport() != null, "进入检查页时已经执行检查");
        assertTrue(flow.next());
        assertInstanceOf(SummaryPage.class, flow.currentPage());
        assertEquals("立即安装", flow.currentPage().getNextLabel(), "产品消息文件覆盖了框架的文字");

        assertTrue(flow.next());
        assertInstanceOf(InstallPage.class, flow.currentPage());
        InstallPage ip = (InstallPage) flow.currentPage();
        for (int i = 0; i < 200 && !ip.isFinished(); i++) {
            Thread.sleep(50);
        }
        assertTrue(ip.isSucceeded(), () -> String.join("\n", flow.install().log()));
        assertFalse(flow.prev(), "安装开始后不能后退");
        assertTrue(flow.next());
        assertInstanceOf(FinishPage.class, flow.currentPage());
        assertEquals("安装完成，服务端口 7000。", flow.currentPage().getMessage());
        assertTrue(flow.currentPage().getButton(InstallerPage.Button.FINISH).visible());
        assertTrue(Files.exists(Path.of(root("demo/bin/demo"))));
    }

    private java.util.List<String> visibleFields() {
        return flow.currentPage().getFields().stream().filter(f -> f.isValue() && f.isVisible(flow.vars()))
                .map(org.slackerdb.installer.Field::getKey).toList();
    }

    @Test
    void switchingLanguageRecreatesPagesAndKeepsValues() {
        assertTrue(flow.next());
        assertInstanceOf(LicensePage.class, flow.currentPage());
        assertFalse(flow.next());
        assertFalse(flow.status(flow.currentPage()).fieldErrors().isEmpty());
        InstallerPage before = flow.currentPage();
        flow.vars().set(LicensePage.ACCEPTED, true);

        flow.setLanguage(Language.EN);
        InstallerPage after = flow.currentPage();
        assertInstanceOf(LicensePage.class, after);
        assertNotSame(before, after, "页面重新创建，init() 重新执行");
        assertEquals("License Agreement", after.getTitle());
        assertEquals("I have read and accept the license agreement above", after.getFields().getFirst().getLabel());
        assertTrue(flow.status(after).fieldErrors().isEmpty(), "旧语言的校验消息清空");
        assertTrue(flow.vars().getBool(LicensePage.ACCEPTED), "已填写的值保留");
        assertTrue(flow.visited(0));
        assertEquals("Welcome", flow.pages().getFirst().getTitle());

        assertTrue(flow.next());
        assertTrue(flow.next());
        assertTrue(flow.next());
        assertTrue(flow.next());
        flow.vars().set("install.dir", root("demo"));
        assertTrue(flow.next());
        assertTrue(flow.next());
        flow.vars().set("data.dir", root("data"));
        assertTrue(flow.next());
        flow.vars().set("admin.password", "secret123");
        flow.vars().set("admin.passwordConfirm", "secret123");
        assertTrue(flow.next());
        assertEquals("Service Settings", flow.currentPage().getTitle(), "产品文字来自产品的消息文件");
        assertEquals("Service port", flow.currentPage().getFields().getFirst().getLabel(), "标签自动取 demo.port.label");
        assertEquals("The port clients connect to", flow.currentPage().getFields().getFirst().getHelp());

        flow.setLanguage(Language.ZH);
        assertEquals("服务设置", flow.currentPage().getTitle());
        assertEquals(root("demo"), flow.vars().getString("install.dir"));
    }

    @Test
    void loadingPartialFileJumpsToFirstMissingPage() {
        var errors = flow.load("""
                license:
                  accepted: true
                install:
                  dir: %s
                data:
                  dir: %s
                """.formatted(root("demo"), root("data")));
        assertTrue(errors.isEmpty(), errors.render(""));
        assertInstanceOf(AdminAccountPage.class, flow.currentPage(), "停在第一个缺值的页面");
        assertTrue(flow.status(flow.currentPage()).fieldErrors().containsKey("admin.password"));
        assertTrue(flow.visited(1), "前面的页面算已走过，可以点回去");
        assertTrue(flow.back(1));
        assertInstanceOf(LicensePage.class, flow.currentPage());
    }

    @Test
    void completeFileJumpsToSummary() {
        flow.load("""
                license:
                  accepted: true
                install:
                  dir: %s
                data:
                  dir: %s
                admin:
                  password: ${env:NOPE_NOT_SET}
                """.formatted(root("demo"), root("data")));
        assertInstanceOf(AdminAccountPage.class, flow.currentPage(), "环境变量没定义也算缺值");
    }

    @Test
    void savedFileLoadsBack() {
        flow.vars().set(LicensePage.ACCEPTED, true);
        flow.vars().set("install.dir", root("demo"));
        String saved = flow.responseFile(ResponseFiles.Mode.SAVE);
        assertTrue(saved.contains("还有"), "不完整时文件头有提示");
        var errors = flow.load(saved);
        assertTrue(errors.isEmpty(), errors.render(""));
    }

    @Test
    void responseFileOfAnotherProductIsRejected() {
        var errors = flow.load("product: other\n");
        assertFalse(errors.isEmpty());
        assertInstanceOf(WelcomePage.class, flow.currentPage());
    }
}
