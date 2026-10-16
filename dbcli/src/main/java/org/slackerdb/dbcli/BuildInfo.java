package org.slackerdb.dbcli;

import java.io.InputStream;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Properties;

/**
 * dbcli 的构建信息（客户端名字 / 细粒度版本 / 构建时刻）。
 *
 * <p>数据来自<b>构建期生成</b>的 classpath 资源
 * {@code /org/slackerdb/dbcli/version.properties}（由 {@code dbcli/build-tools/BuildInfoGenerator.java}
 * 写到 {@code target/generated-resources}，随资源拷贝进 {@code target/classes} 与 jar）。</p>
 *
 * <p><b>为什么源码树里不留可手工编辑的同名资源</b>：那样"jar 里的版本"就与 POM 无关了，
 * 谁改了资源都没人发现；而细粒度版本（构建时刻 + git 短提交 + 工作区脏标记）本来就无法手工维护。
 * 于是版本的唯一来源是构建，本类只负责把它读出来并格式化。</p>
 *
 * <p><b>读不到时的降级</b>：一律给可读的 {@code unknown}，<b>绝不</b>把 {@code ${project.version}}
 * 这类未替换的占位符漏到用户看得见的输出里（服务端那边的 fallback 有这个坑，这里刻意避开）。
 * 读取失败也不抛异常：版本信息缺失不该让客户端起不来。</p>
 *
 * <p>时间转换沿用服务端 {@code Main} 的思路（ISO 即时 → 本地时间）：这里资源里存的是构建时的
 * 紧凑本地时刻 {@code yyyyMMdd.HHmmss}，按 {@link ZoneId#systemDefault()} 解析后格式化成
 * {@code [CLIENT] Build Time: yyyy-MM-dd HH:mm:ss}。</p>
 *
 * <p><b>输出的两行形态镜像服务端</b>：dbserver 的 {@code --version} 打
 * {@code [SERVER] VERSION: …} / {@code [SERVER] Build Time: …}（见 {@code dbserver/Main.java}），
 * 客户端这边用同前缀风格的 {@code [CLIENT]}，让两边的版本行在日志里一眼能分辨是谁打的。
 * 客户端名字（{@link #name()}）不再出现在 {@code --version} 里 —— 横幅与 {@code --help} 抬头
 * 已经带着名字，{@code --version} 只回答"版本与构建时刻"这两个问题。</p>
 */
public final class BuildInfo {

    /** 生成物在 classpath 上的位置（与打包时的资源路径一致；命名空间化，避免与别家的 version.properties 撞名）。 */
    private static final String VERSION_RESOURCE = "/org/slackerdb/dbcli/version.properties";

    /** 资源缺失时的客户端名字（与模板里的取值一致）。 */
    private static final String DEFAULT_NAME = "dbcli (SlackerDB command line client)";

    /** 读不到任何信息时的可读占位值。 */
    private static final String UNKNOWN = "unknown";

    /** 资源里 {@code dbcli.build.timestamp} 的格式（构建期写出，紧凑、无分隔符）。 */
    private static final DateTimeFormatter BUILD_TIMESTAMP_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd.HHmmss");

    /** 展示给用户的本地构建时间格式。 */
    private static final DateTimeFormatter READABLE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final String NAME;
    private static final String VERSION;
    private static final String BUILD_TIME;

    static {
        String name = DEFAULT_NAME;
        String version = UNKNOWN;
        String buildTime = UNKNOWN;
        try (InputStream in = BuildInfo.class.getResourceAsStream(VERSION_RESOURCE)) {
            if (in != null) {
                Properties properties = new Properties();
                properties.load(in);
                name = usable(properties.getProperty("dbcli.name"), name);
                version = usable(properties.getProperty("dbcli.version"), UNKNOWN);
                buildTime = toLocalTime(properties.getProperty("dbcli.build.timestamp"));
            }
        } catch (Exception ignored) {
            // 版本信息拿不到不影响任何功能：退化成 unknown，不抛异常、不打印占位符
        }
        NAME = name;
        VERSION = version;
        BUILD_TIME = buildTime;
    }

    private BuildInfo() {
    }

    /** 客户端名字，例如 {@code dbcli (SlackerDB command line client)}。 */
    public static String name() {
        return NAME;
    }

    /** 细粒度版本，例如 {@code 0.2.1+20261016.133245-9f1e15b}；读不到时是 {@code unknown}。 */
    public static String version() {
        return VERSION;
    }

    /** 本地构建时间，例如 {@code 2026-10-16 13:32:45}；读不到时是 {@code unknown}。 */
    public static String buildTime() {
        return BUILD_TIME;
    }

    /**
     * {@code --version} 的两行输出，**镜像服务端的形态**（{@code [SERVER] VERSION: …}）：
     * 第一行 {@code [CLIENT] VERSION: <细粒度版本>}，第二行 {@code [CLIENT] Build Time: <本地时间>}。
     *
     * <p>客户端名字<b>不</b>出现在这里：横幅（{@code repl/InteractiveConsole}）与 {@code --help} 抬头
     * 已经带着名字，{@code --version} 只回答"版本与构建时刻"。前导 {@code [CLIENT]} 让它在日志里
     * 与 dbserver 的 {@code [SERVER]} 行一样能一眼看出是谁打印的。</p>
     *
     * <p>picocli 的 {@code IVersionProvider} 用法见 {@link CliVersionProvider}；
     * 这里把行拼装放在一处，命令行与测试都只认这一个口径。</p>
     */
    public static String[] versionLines() {
        return new String[]{"[CLIENT] VERSION: " + VERSION, "[CLIENT] Build Time: " + BUILD_TIME};
    }

    /** 键缺失、为空、或残留未替换的 {@code ${...}} 占位符时都退回给定默认值。 */
    private static String usable(String value, String fallback) {
        if (value == null || value.isBlank() || value.contains("${")) {
            return fallback;
        }
        return value.trim();
    }

    /** 紧凑构建时刻 → 本地可读时间；解析不了就给 {@code unknown}（绝不回显原始占位符）。 */
    private static String toLocalTime(String compactTimestamp) {
        String checked = usable(compactTimestamp, null);
        if (checked == null) {
            return UNKNOWN;
        }
        try {
            return READABLE_FORMAT.format(LocalDateTime.parse(checked, BUILD_TIMESTAMP_FORMAT)
                    .atZone(ZoneId.systemDefault()));
        } catch (RuntimeException notCompact) {
            return UNKNOWN;
        }
    }
}
