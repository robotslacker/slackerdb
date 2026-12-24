package org.slackerdb.installer.fulldemo;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.installer.testing.InstallerTester;
import org.slackerdb.installer.testing.TestPayloads;
import org.slackerdb.installer.testing.TestRun;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** “节点目录”字段、不能选的选项、内部组件、等待全部节点的动作。 */
@Timeout(60)
class NodeDirsTest {

    private static final List<String> NODES = List.of("n1", "n2", "n3", "n4", "n5", "n6");

    @TempDir
    Path tmp;
    InstallerTester t;

    @BeforeEach
    void setUp() throws Exception {
        NodeDirsDemoInstaller.STARTED.set(0);
        Path home = TestPayloads.builder(Files.createDirectories(tmp.resolve("pkg")))
                .common("docs/readme.txt", "docs")
                .platform("linux-x64", "bin/demo", "#!/bin/sh\n")
                .platform("linux-x64", "agent/agent", "#!/bin/sh\n")
                .build();
        t = InstallerTester.of(NodeDirsDemoInstaller.class, Files.createDirectories(tmp.resolve("root"))).packageHome(home);
    }

    /** 六个节点，各有自己的程序目录 ${root}/<节点>/demo。 */
    private static String yaml(String agent) {
        StringBuilder nodes = new StringBuilder("mode: cluster\n  nodes:\n");
        NODES.forEach(n -> nodes.append("    - host: ").append(n).append("\n      dir: ${root}/").append(n).append("/demo\n"));
        return FullDemoTest.LOCAL.replace("mode: local", nodes.toString().stripTrailing()) + "agent:\n" + agent.indent(2);
    }

    private static final String TWO = """
            nodes:
              - host: n1
                dirs: [/disk1/agent, /disk2/agent]
              - host: n3
                address: 10.0.0.3
                dirs: [/data/agent]
            """;

    @Test
    void internalComponentOnlyOnSelectedNodes() {
        TestRun run = t.run(yaml(TWO));
        assertEquals(0, run.exitCode(), run::toString);
        for (String n : NODES) {
            assertTrue(run.exists(n + "/demo/bin/demo"), n);
            assertEquals(List.of("n1", "n3").contains(n), run.exists(n + "/demo/agent/agent"), n);
        }
        // 重复安装时去掉 n3：它的 agent 文件被清理
        run = t.run(yaml("nodes: [{host: n1, dirs: [/disk1/agent]}]"));
        assertEquals(0, run.exitCode(), run::toString);
        assertTrue(run.exists("n1/demo/agent/agent"));
        assertFalse(run.exists("n3/demo/agent/agent"));
    }

    /** 节点数大于并行度：等待全部节点不能死锁，而且确实等到了最慢的。 */
    @Test
    void actionWaitsForAllNodes() {
        TestRun run = t.run(yaml(TWO));
        assertEquals(0, run.exitCode(), run::toString);
        NODES.forEach(n -> assertEquals("6", run.read(n + "/demo/ready").strip(), n));
    }

    @Test
    void failureBeforeTheWaitStopsAllNodes() throws Exception {
        Files.createDirectories(t.root().resolve("n2"));
        Files.writeString(t.root().resolve("n2/FAIL"), "");
        TestRun run = t.run(yaml(TWO));
        assertEquals(2, run.exitCode(), run::toString);
        assertTrue(run.output().contains("agent broken on n2") && run.output().contains("节点 n2 已经失败"), run.output());
        for (String n : NODES) {
            assertFalse(run.nodeSucceeded(n), n);
            assertFalse(run.exists(n + "/demo/bin/demo"), "已撤销：" + n);
        }
    }

    @Test
    void failureAfterTheWaitKeepsOtherNodes() {
        TestRun run = t.runFailingAt(yaml(TWO), "n4:AgentReady");
        assertEquals(3, run.exitCode(), run::toString);
        assertFalse(run.nodeSucceeded("n4"));
        assertTrue(run.nodeSucceeded("n1") && run.nodeSucceeded("n6"), run.output());
    }

    @Test
    void wrongValuesAreReported() {
        assertProblem("nodes: [{host: n9, dirs: [/a]}]", "n9");
        assertProblem("nodes: [{host: n1, dirs: [a/b]}]", "a/b");
        assertProblem("nodes: [{host: n1, dirs: [/a, /a/]}]", "写了两次");
        assertProblem("nodes: [{host: n1, dirs: []}]", "n1");
        AssertionError unknown = org.junit.jupiter.api.Assertions.assertThrows(AssertionError.class,
                () -> t.validate(yaml("nodes: [{host: n1, dir: /a}]")));
        assertTrue(unknown.getMessage().contains("不认识的项：dir"), unknown.getMessage());
        assertProblem("nodes: []", "至少选择一个节点");
        assertProblem("mode: cloud", "no cloud here");
        // 没有写时是全部节点，但目录还没有填
        assertProblem("mode: on", "n1, n2, n3, n4, n5, n6");
        assertEquals(List.of(), t.validate(yaml("mode: off".replace("off", "\"off\""))));
    }

    private void assertProblem(String agent, String text) {
        List<String> problems = t.validate(yaml(agent.replace("mode: on", "mode: \"on\"")));
        assertTrue(problems.stream().anyMatch(p -> p.contains(text)), agent + " -> " + problems);
    }

    @Test
    void savedAndLoadedAgain() {
        String saved = t.saved(yaml(TWO));
        assertTrue(saved.contains("address: 10.0.0.3") && saved.contains("/disk2/agent"), saved);
        assertEquals(List.of(), t.validate(saved).stream().filter(p -> p.contains("agent")).toList(), saved);
        assertTrue(t.sample().contains("agent:"), t.sample());
    }
}
