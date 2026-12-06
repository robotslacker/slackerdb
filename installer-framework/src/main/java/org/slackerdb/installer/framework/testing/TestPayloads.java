package org.slackerdb.installer.framework.testing;

import org.slackerdb.installer.framework.payload.PayloadStore;
import org.slackerdb.installer.framework.payload.TarWriter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeSet;

/**
 * 在临时目录里生成一个最小的安装包（F-TST-03）：{@code payload/common.tar.gz}、{@code payload/<平台>.tar.gz}
 * 和 {@code SHA256SUMS}，结构与 pack.sh 的产物相同。
 *
 * <pre>
 * Path home = TestPayloads.builder(tmp)
 *     .common("lib/demo.jar", "jar")
 *     .platform("linux-x64", "bin/demo", "#!/bin/sh\necho demo\n")
 *     .build();
 * </pre>
 */
public final class TestPayloads {

    private final Path home;
    private final Map<String, String> common = new LinkedHashMap<>();
    private final Map<String, Map<String, String>> platforms = new LinkedHashMap<>();

    private TestPayloads(Path home) {
        this.home = home;
    }

    public static TestPayloads builder(Path home) {
        return new TestPayloads(home);
    }

    public TestPayloads common(String path, String content) {
        common.put(path, content);
        return this;
    }

    public TestPayloads platform(String platformId, String path, String content) {
        platforms.computeIfAbsent(platformId, k -> new LinkedHashMap<>()).put(path, content);
        return this;
    }

    /** 只声明平台（空 payload）。 */
    public TestPayloads platform(String platformId) {
        platforms.computeIfAbsent(platformId, k -> new LinkedHashMap<>());
        return this;
    }

    public Path build() {
        try {
            Path payload = home.resolve("payload");
            Files.createDirectories(payload);
            StringBuilder sums = new StringBuilder();
            if (!common.isEmpty()) {
                write(payload.resolve("common.tar.gz"), common);
                sums.append(PayloadStore.sha256(payload.resolve("common.tar.gz"))).append("  payload/common.tar.gz\n");
            }
            for (Map.Entry<String, Map<String, String>> e : platforms.entrySet()) {
                Path a = payload.resolve(e.getKey() + ".tar.gz");
                write(a, e.getValue());
                sums.append(PayloadStore.sha256(a)).append("  payload/").append(e.getKey()).append(".tar.gz\n");
            }
            Files.writeString(home.resolve("SHA256SUMS"), sums.toString(), StandardCharsets.UTF_8);
            return home;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void write(Path archive, Map<String, String> files) throws IOException {
        try (TarWriter w = new TarWriter(archive)) {
            TreeSet<String> dirs = new TreeSet<>();
            for (String f : files.keySet()) {
                String p = f;
                int i;
                while ((i = p.lastIndexOf('/')) > 0) {
                    p = p.substring(0, i);
                    dirs.add(p);
                }
            }
            for (String d : dirs) {
                w.directory(d);
            }
            for (Map.Entry<String, String> f : files.entrySet()) {
                boolean exec = f.getKey().startsWith("bin/") || f.getValue().startsWith("#!");
                w.file(f.getKey(), f.getValue().getBytes(StandardCharsets.UTF_8), exec ? 0755 : 0644);
            }
        }
    }
}
