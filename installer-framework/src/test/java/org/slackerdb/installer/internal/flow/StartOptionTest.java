package org.slackerdb.installer.internal.flow;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.installer.FinishPage;
import org.slackerdb.installer.FormPage;
import org.slackerdb.installer.InstallPage;
import org.slackerdb.installer.InstallerApp;
import org.slackerdb.installer.InstallerPage;
import org.slackerdb.installer.Result;
import org.slackerdb.installer.SelectSoftwareTargetPage;
import org.slackerdb.installer.ServiceAction;
import org.slackerdb.installer.SummaryPage;
import org.slackerdb.installer.WelcomePage;
import org.slackerdb.installer.internal.Launcher;
import org.slackerdb.installer.internal.target.Platform;
import org.slackerdb.installer.testing.InstallerTester;
import org.slackerdb.installer.testing.TempDirTarget;
import org.slackerdb.installer.testing.TestPayloads;
import org.slackerdb.installer.testing.TestRun;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 摘要页的启动选项（SummaryPage.addStartOption）、页面的二次确认（confirmation）、只用于部分节点的数据目录。 */
class StartOptionTest {

    public static class App extends InstallerApp {
        @Override
        public void configure() {
            setProductId("mini");
            setProductName("Mini");
            setVersion("1");
            addWelcomePage(WelcomePage.class);
            addSelectSoftwareTargetPage(SelectSoftwareTargetPage.class);
            addPage(Ask.class);
            addSummaryPage(Summary.class);
            addInstallPage(Install.class);
            addFinishPage(FinishPage.class);
        }
    }

    public static class Ask extends FormPage {
        @Override
        public void init() {
            setTitle("Ask");
            addTextField("mini.level", "level").defaultValue("weak");
            addDirectoryField("mini.data", "data").optional().dataDirectory().onlyOnNodes(() -> List.of("elsewhere"));
        }

        @Override
        public String confirmation() {
            return "weak".equals(getString("mini.level")) ? "really weak?" : null;
        }

        @Override
        public boolean onNext() {
            set("_derived", getString("mini.level"));
            return !"stop".equals(getString("mini.level"));
        }
    }

    public static class Summary extends SummaryPage {
        @Override
        public void init() {
            addStartOption(v -> !"hidden".equals(v.getString("mini.level")));
        }
    }

    public static class Install extends InstallPage {
        @Override
        public void init() {
            addAction(Normal.class);
            addAction(Needed.class);
        }
    }

    public static class Normal extends ServiceAction {
        @Override
        public void init() {
            setServiceName("mini-normal");
            setCommand("/bin/true");
        }
    }

    public static class Needed extends ServiceAction {
        @Override
        public void init() {
            setServiceName("mini-needed");
            setCommand("/bin/true");
            setAlwaysStart(true);
        }
    }

    @TempDir
    Path tmp;
    Path home;

    @BeforeEach
    void setUp() throws Exception {
        home = TestPayloads.builder(Files.createDirectories(tmp.resolve("pkg"))).platform("linux-x64", "bin/x", "x").build();
    }

    private InstallerTester tester() throws Exception {
        return InstallerTester.of(App.class, Files.createDirectories(tmp.resolve("root"))).packageHome(home);
    }

    private static String yaml(String level, String more) {
        return "install:\n  dir: ${root}/mini\nmini:\n  level: " + level + "\n  data: ${root}/data\n" + more;
    }

    private static boolean started(TestRun run, String service) {
        return run.privilegedCommands("local").stream().anyMatch(c -> c.contains("systemctl restart " + service));
    }

    @Test
    void userDecidesWhetherServicesStart() throws Exception {
        TestRun run = tester().run(yaml("ok", "service:\n  start: false\n"));
        assertEquals(0, run.exitCode(), run::toString);
        assertFalse(started(run, "mini-normal"));
        assertTrue(started(run, "mini-needed"));
        assertFalse(run.exists("data"), "数据目录不用于这个节点");
        assertTrue(started(tester().run(yaml("ok", "")), "mini-normal"), "缺省启动");
        assertTrue(started(tester().run(yaml("hidden", "service:\n  start: false\n")), "mini-normal"), "没有显示选项时启动");
        assertEquals(1, tester().run(yaml("ok", "service:\n  start: maybe\n")).exitCode());
    }

    @Test
    void headlessNeedsYes() throws Exception {
        TestRun run = tester().answerYes(false).run(yaml("weak", ""));
        assertEquals(1, run.exitCode());
        assertTrue(run.output().contains("really weak?") && run.output().contains("--yes"), run.output());
        assertEquals(0, tester().run(yaml("weak", "")).exitCode());
    }

    @Test
    void loadedFileStopsWhereConfirmationIsNeeded() {
        boolean[] answer = {false};
        List<String> questions = new ArrayList<>();
        TempDirTarget local = new TempDirTarget("local");
        var rt = Launcher.runtime(InstallerApp.create(App.class), home).logsDir(tmp.resolve("logs"))
                .localPlatform(Platform.LINUX_X64).connector((node, d) -> local).build();
        PageFlow flow = new PageFlow(InstallerApp.create(App.class), rt, new Interaction() {
            @Override
            public boolean confirm(String message) {
                questions.add(message);
                return answer[0];
            }

            @Override
            public void message(InstallerPage page, Result.Level level, String message) {
            }
        }, false);
        try {
            flow.start();
            flow.load(yaml("weak", "").replace("${root}", tmp.resolve("root").toString()));
            assertInstanceOf(Ask.class, flow.currentPage(), "快进不能跳过确认");
            assertTrue(questions.isEmpty());
            assertFalse(flow.next());
            assertEquals(List.of("really weak?"), questions);
            answer[0] = true;
            assertTrue(flow.next());
            assertInstanceOf(SummaryPage.class, flow.currentPage());

            assertTrue(flow.back(0));
            flow.load("mini:\n  level: ok\n");
            assertInstanceOf(SummaryPage.class, flow.currentPage());
            assertEquals("ok", flow.vars().getString("_derived"), "快进也调用 onNext");
            assertTrue(flow.back(0));
            flow.load("mini:\n  level: stop\n");
            assertInstanceOf(Ask.class, flow.currentPage(), "onNext 返回 false 时停住");
        } finally {
            flow.close();
        }
    }
}
