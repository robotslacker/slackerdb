package org.slackerdb.dbcli;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 版本信息的**来源**测试：它必须是构建期生成的，源码树里不能有可手工编辑的同名资源。
 *
 * <p>为什么这条要单独测：版本信息"不准"的根因不是代码写错，而是"存在一个能被人手改、
 * 且改了不会被发现"的版本源。因此这里同时锁住三件事：</p>
 * <ol>
 *   <li>源码树里**没有** {@code src/main/resources/org/slackerdb/dbcli/version.properties}；</li>
 *   <li>classpath 上的版本信息是可读的（构建期生成物已随资源拷贝进入）；</li>
 *   <li>三个键齐全、形状正确（版本号是纯版本号、构建时刻单列一个键），且**不含** Maven 的
 *       {@code ${...}} 占位符（读不到时应当是可读的 {@code unknown}，而不是把占位符漏给用户）。</li>
 * </ol>
 *
 * <p>jar 内的证据（standalone jar 里该条目的字节）属于打包期的验证，在构建报告里给出，
 * 单测这一层只保证"生成 + 拷贝"这条链路，因为它才是回归面。</p>
 */
class BuildInfoTest {

    /** 项目版本号形状：{@code <major>.<minor>.<patch>}，**不含**构建时刻与 git 信息。 */
    private static final String PROJECT_VERSION = "\\d+\\.\\d+\\.\\d+";

    /** 构建时刻的形状：它只允许出现在 {@code dbcli.build.timestamp} 与 {@code Build Time} 行。 */
    private static final String BUILD_STAMP_SHAPE = "\\+\\d{8}\\.\\d{6}";

    @Test
    @DisplayName("源码树里不得存在可手工编辑的 version.properties（唯一来源是构建）")
    void sourceTreeHasNoEditableVersionResource() {
        Path handEditable = Path.of("src", "main", "resources", "org", "slackerdb", "dbcli",
                "version.properties");

        assertFalse(Files.exists(handEditable),
                "版本源必须是构建产物（target/generated-resources），源码树里不得留同名可编辑文件: "
                        + handEditable.toAbsolutePath());
    }

    @Test
    @DisplayName("构建期生成的 version.properties：三个键齐全、版本号是纯版本、无未替换占位符")
    void generatedVersionPropertiesIsWellFormed() throws Exception {
        Properties properties = new Properties();
        try (InputStream in = BuildInfo.class.getResourceAsStream(
                "/org/slackerdb/dbcli/version.properties")) {
            assertNotNull(in, "classpath 上应当有构建期生成的 version.properties");
            properties.load(in);
        }

        String name = properties.getProperty("dbcli.name");
        String version = properties.getProperty("dbcli.version");
        String timestamp = properties.getProperty("dbcli.build.timestamp");

        assertNotNull(name, "缺少 dbcli.name");
        assertTrue(name.contains("dbcli"), name);
        assertNotNull(version, "缺少 dbcli.version");
        assertTrue(version.matches(PROJECT_VERSION),
                "dbcli.version 必须是纯项目版本号 <major>.<minor>.<patch>（不含构建时刻、无 git 信息），实际: " + version);
        assertFalse(version.matches("(?s).*" + BUILD_STAMP_SHAPE + ".*"),
                "dbcli.version 里不得再掺构建时刻（时刻只放在 dbcli.build.timestamp）: " + version);
        assertFalse(version.contains("-dirty"), "版本号不该再有 -dirty: " + version);
        assertFalse(version.matches(".*\\+\\d{8}\\.\\d{6}-.*"),
                "版本号不该再追加 -<git 短提交>: " + version);
        assertNotNull(timestamp, "缺少 dbcli.build.timestamp");
        assertTrue(timestamp.matches("\\d{8}\\.\\d{6}"),
                "dbcli.build.timestamp 应是构建时刻 yyyyMMdd.HHmmss，实际: " + timestamp);

        String raw = readResource();
        // 生成物的**取值**里不得留下未替换的 Maven 占位符（读不到时应当是可读的 unknown）
        String valueLines = raw.lines()
                .filter(line -> !line.startsWith("#"))
                .reduce("", (left, right) -> left + "\n" + right);
        assertFalse(valueLines.contains("${"), "生成物取值里不得留下未替换的占位符:\n" + raw);
        assertFalse(valueLines.contains("project.version"), raw);
        assertFalse(valueLines.contains("maven.build.timestamp"), raw);
    }

    @Test
    @DisplayName("BuildInfo 与生成物口径一致：--version 的两行（[CLIENT] …）由这里拼出，读不到时给 unknown")
    void buildInfoMatchesTheGeneratedResource() throws Exception {
        Properties properties = new Properties();
        try (InputStream in = BuildInfo.class.getResourceAsStream(
                "/org/slackerdb/dbcli/version.properties")) {
            assertNotNull(in);
            properties.load(in);
        }

        assertTrue(BuildInfo.name().contains("dbcli"), BuildInfo.name());
        assertTrue(BuildInfo.version().matches(PROJECT_VERSION), BuildInfo.version());
        // 资源里存的是紧凑本地时刻，展示层是 yyyy-MM-dd HH:mm:ss（按同一套格式化规则换算后比对）
        String compact = properties.getProperty("dbcli.build.timestamp");
        String readable = java.time.LocalDateTime
                .parse(compact, java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd.HHmmss"))
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        assertTrue(BuildInfo.buildTime().equals(readable),
                "BuildInfo.buildTime() 应当把紧凑时刻格式化成本地可读时间（期望 " + readable
                        + "，实际 " + BuildInfo.buildTime() + "）");

        String[] lines = BuildInfo.versionLines();
        assertTrue(lines.length == 2, "版本输出必须是两行");
        // 两行形态镜像服务端的 [SERVER] VERSION: …/[SERVER] Build Time: …；客户端名字不在这里
        assertTrue(lines[0].equals("[CLIENT] VERSION: " + BuildInfo.version()), lines[0]);
        assertTrue(lines[1].equals("[CLIENT] Build Time: " + BuildInfo.buildTime()), lines[1]);
        // 构建时刻**只**在第二行：第一行是同一个发行版本在任何一次构建里都相同的纯版本号
        assertTrue(lines[0].equals("[CLIENT] VERSION: " + properties.getProperty("dbcli.version")),
                "第一行应当就是生成物里的纯版本号: " + lines[0]);
        assertFalse(lines[0].matches("(?s).*" + BUILD_STAMP_SHAPE + ".*"),
                "第一行里不得出现构建时刻（它在第二行）: " + lines[0]);
        assertFalse(lines[0].contains(BuildInfo.name()),
                "客户端名字不该再出现在 --version 的两行里: " + lines[0]);
    }

    private static String readResource() throws Exception {
        try (InputStream in = BuildInfo.class.getResourceAsStream(
                "/org/slackerdb/dbcli/version.properties")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
