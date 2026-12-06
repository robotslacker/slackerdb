package org.slackerdb.example.hello;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.installer.Language;
import org.slackerdb.installer.Result;
import org.slackerdb.installer.testing.InstallerTester;
import org.slackerdb.installer.testing.TestPayloads;
import org.slackerdb.installer.testing.TestRun;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 安装程序的测试：在临时目录里像 install.sh -f 一样真实执行，不需要虚拟机、root 或浏览器。
 * 响应文件里的 ${root} 会替换成临时目录。
 */
@DisabledOnOs(OS.WINDOWS)
class HelloInstallerTest {

    static final String RESPONSE = """
            license:
              accepted: true
            install:
              dir: ${root}/hello
            hello:
              greeting: Hi there
              dataDir: ${root}/data
            """;

    @TempDir
    Path tmp;
    InstallerTester tester;

    @BeforeEach
    void setUp() throws Exception {
        // 一个最小的安装包：与 pack.sh 产物结构相同
        Path pkg = TestPayloads.builder(Files.createDirectories(tmp.resolve("pkg")))
                .common("bin/hello-server", "#!/bin/sh\n")
                .common("README.txt", "hello")
                .platform("linux-x64")
                .build();
        tester = InstallerTester.of(HelloInstaller.class, Files.createDirectories(tmp.resolve("root")))
                .packageHome(pkg);
    }

    @Test
    void installs() {
        TestRun run = tester.run(RESPONSE);
        assertEquals(0, run.exitCode(), run.output());
        assertTrue(run.exists("hello/bin/hello-server"));
        assertTrue(run.read("hello/conf/hello.conf").contains("greeting=Hi there"));
        assertTrue(run.read("hello/conf/hello.conf").contains("interval=60"), "没写的字段用默认值");
        assertTrue(run.exists("data"), "数据目录已创建");
        assertTrue(run.privilegedCommands("local").stream().anyMatch(c -> c.contains("systemctl restart hello-server")));
    }

    @Test
    void failedInstallIsRolledBackButDataIsKept() throws Exception {
        Files.createDirectories(tester.root().resolve("data"));
        Files.writeString(tester.root().resolve("data/hello.log"), "old log");
        TestRun run = tester.runFailingAt(RESPONSE, "HelloService");
        assertEquals(2, run.exitCode());
        assertFalse(run.exists("hello"), "本次新建的程序目录被删除");
        assertTrue(run.exists("data/hello.log"), "已有数据保留");
    }

    @Test
    void licenseMustBeAccepted() {
        TestRun run = tester.run(RESPONSE.replace("accepted: true", "accepted: false"));
        assertEquals(1, run.exitCode());
        assertTrue(run.output().contains("许可协议"), run.output());
    }

    @Test
    void targetPageRules() {
        HelloTargetPage page = tester.page(HelloTargetPage.class, RESPONSE);
        Result r = page.checkAccess(tester.host("local"), tester.root().resolve("my hello").toString());
        assertTrue(r.isError());
        assertTrue(page.checkUid(tester.host("local")).isWarn(), "测试目标机默认是 root");
    }

    @Test
    void englishInterface() {
        tester.language(Language.EN);
        TestRun run = tester.run(RESPONSE.replace("accepted: true", "accepted: false"));
        assertTrue(run.output().contains("You must accept the license agreement"), run.output());
        assertTrue(tester.sample().contains("greeting: Hello, world   # Greeting (required)"), tester.sample());
        HelloTargetPage page = tester.page(HelloTargetPage.class, RESPONSE);
        assertEquals("The path cannot contain spaces",
                page.checkAccess(tester.host("local"), tester.root().resolve("a b").toString()).message());
    }

    /** 中英文消息文件的 key 一致，跑过的场景里没有用到未定义的 key。 */
    @Test
    void messagesAreComplete() {
        tester.run(RESPONSE);
        tester.language(Language.EN).run(RESPONSE);
        assertEquals(List.of(), tester.missingMessages());
    }

    @Test
    void sampleResponseFileIsComplete() {
        String sample = tester.sample();
        assertTrue(sample.contains("greeting: Hello, world"), sample);
        assertTrue(sample.contains("dataDir: /var/lib/hello"), sample);
    }
}
