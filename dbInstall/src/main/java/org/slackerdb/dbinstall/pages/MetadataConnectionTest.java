package org.slackerdb.dbinstall.pages;

import org.slackerdb.dbinstall.MetaType;
import org.slackerdb.dbinstall.actions.SharedProbeAction;
import org.slackerdb.dbinstall.model.SharedSettings;
import org.slackerdb.installer.Messages;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * “测试连接”：安装之前检查 PostgreSQL / quack 元数据库。
 * <ol>
 *   <li>每个节点能否连上它的端口（节点上这时还没有 DuckDB，只测 TCP）；</li>
 *   <li>在运行安装器的机器上，用安装包里的 DuckDB 和离线扩展真正登录一次（与安装时每个节点执行的探针是同一个程序）。</li>
 * </ol>
 */
final class MetadataConnectionTest {

    private static final int LOGIN_SECONDS = 60;

    private MetadataConnectionTest() {
    }

    /** 连接串里的主机和端口；没有写主机（libpq 用本地 socket）时为 null。 */
    static String[] hostPort(String url) {
        if (url.startsWith("quack:")) {
            String hp = url.substring("quack:".length()).split("\\?")[0].replaceFirst("^//", "");
            int i = hp.lastIndexOf(':');
            return new String[]{hp.substring(0, i), hp.substring(i + 1)};
        }
        String host = libpqValue(url, "host");
        String port = libpqValue(url, "port");
        if (host == null || host.startsWith("/") || host.contains(",")) {
            return null;   // 没有主机、socket 目录、多主机：交给登录测试
        }
        return new String[]{host, port != null && port.matches("\\d{1,5}") ? port : "5432"};
    }

    private static String libpqValue(String url, String key) {
        Matcher m = Pattern.compile("(?:^|[\\s?&:])" + key + "\\s*=\\s*'?([^\\s'?&]+)").matcher(url);
        return m.find() ? m.group(1) : null;
    }

    /** 登录测试需要的文件在安装包里缺了哪个；都有时为 null。 */
    static String unavailable(Set<String> files, MetaType type) {
        if (files.stream().noneMatch(MetadataConnectionTest::isServerJar)) {
            return "slackerdb-dbserver-*-standalone.jar";
        }
        for (String ext : type.extensions()) {
            if (files.stream().noneMatch(f -> isExtension(f, List.of(ext)))) {
                return ext + ".duckdb_extension";
            }
        }
        return null;
    }

    private static boolean isServerJar(String f) {
        return f.matches("jlib/slackerdb-dbserver-.*-standalone\\.jar");
    }

    private static boolean isExtension(String f, List<String> names) {
        return f.startsWith("extensions/") && names.stream().anyMatch(n -> f.endsWith("/" + n + ".duckdb_extension"));
    }

    /** 在本机登录一次；成功时返回 null，否则返回 DuckDB 的错误。 */
    static String login(SharedSettings s, BiConsumer<Predicate<String>, Path> extract) {
        Path dir = null;
        try {
            dir = Files.createTempDirectory("slackerdb-metatest-");
            extract.accept(f -> isServerJar(f) || isExtension(f, s.metaType().extensions()), dir);
            Path jar;
            try (Stream<Path> jars = Files.list(dir.resolve("jlib"))) {
                jar = jars.findFirst().orElseThrow();
            }
            Path probe = dir.resolve("SharedProbe.java");
            Files.writeString(probe, SharedProbeAction.resource(SharedProbeAction.PROBE_RESOURCE));
            Path out = dir.resolve("out.txt");
            String exe = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win") ? "java.exe" : "java";
            ProcessBuilder pb = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", exe).toString(),
                    "-Dstdout.encoding=UTF-8", "-cp", jar.toString(), probe.toString(), dir.resolve("extensions").toString(),
                    "-", s.metaType().value(), s.probeLocation(), "installer", "-");
            pb.redirectErrorStream(true).redirectOutput(out.toFile());
            if (s.metaPassword() != null && !s.metaPassword().isEmpty()) {
                pb.environment().put("SLACKERDB_PROBE_META_PASSWORD", s.metaPassword());
            }
            Process p = pb.start();
            if (!p.waitFor(LOGIN_SECONDS, TimeUnit.SECONDS)) {
                p.destroyForcibly().waitFor();
                return Messages.get("page.shared.test.timeout");
            }
            String text = new String(Files.readAllBytes(out), StandardCharsets.UTF_8).strip();
            return p.exitValue() == 0 && text.contains("PROBE_OK") ? null : text;
        } catch (IOException e) {
            return e.toString();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return e.toString();
        } finally {
            delete(dir);
        }
    }

    private static void delete(Path dir) {
        if (dir == null) {
            return;
        }
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path p : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (IOException ignored) {
            // 临时目录清理失败不影响结果
        }
    }
}
