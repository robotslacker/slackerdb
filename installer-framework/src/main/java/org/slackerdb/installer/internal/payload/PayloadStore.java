package org.slackerdb.installer.internal.payload;

import org.slackerdb.installer.internal.i18n.I18n;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 安装包中的 payload（F-PAY-01..03）：
 * <pre>
 * &lt;packageHome&gt;/payload/common.tar.gz        与平台无关的程序文件
 * &lt;packageHome&gt;/payload/&lt;platform&gt;.tar.gz   该平台的 JDK 等
 * &lt;packageHome&gt;/SHA256SUMS                     "sha256  payload/xxx.tar.gz"
 * </pre>
 */
public final class PayloadStore {

    public static final String COMMON = "common";

    /** 安装器自己运行用的 JDK 包（{@code runtime-<平台>.tar.gz}）：不属于产品，不会安装到目标机。 */
    public static final String RUNTIME_PREFIX = "runtime-";

    private final Path packageHome;
    private final Map<Path, List<TarEntry>> indexCache = new ConcurrentHashMap<>();
    private final Map<Path, Boolean> verified = new ConcurrentHashMap<>();
    private volatile Map<String, String> checksums;

    public PayloadStore(Path packageHome) {
        this.packageHome = packageHome;
    }

    /** 没有安装包时（例如在 IDE 里只做校验）。 */
    public static PayloadStore none() {
        return new PayloadStore(null);
    }

    public Optional<Path> packageHome() {
        return Optional.ofNullable(packageHome);
    }

    public Path payloadDir() {
        return packageHome == null ? null : packageHome.resolve("payload");
    }

    public Optional<Path> commonArchive() {
        return archive(COMMON);
    }

    public Optional<Path> platformArchive(String platformId) {
        return archive(platformId);
    }

    private Optional<Path> archive(String name) {
        if (packageHome == null) {
            return Optional.empty();
        }
        Path p = payloadDir().resolve(name + ".tar.gz");
        return Files.isRegularFile(p) ? Optional.of(p) : Optional.empty();
    }

    /** 安装包里带了 payload 的平台。 */
    public List<String> availablePlatforms() {
        List<String> out = new ArrayList<>();
        if (packageHome == null || !Files.isDirectory(payloadDir())) {
            return out;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(payloadDir(), "*.tar.gz")) {
            for (Path p : ds) {
                String n = p.getFileName().toString();
                String id = n.substring(0, n.length() - ".tar.gz".length());
                if (!id.equals(COMMON) && !id.startsWith(RUNTIME_PREFIX)) {
                    out.add(id);
                }
            }
        } catch (IOException e) {
            return out;
        }
        out.sort(String::compareTo);
        return out;
    }

    public List<TarEntry> entries(Path archive) {
        return indexCache.computeIfAbsent(archive, a -> {
            try {
                return TarIndex.read(a);
            } catch (IOException e) {
                throw new IllegalStateException(I18n.t("payload.readFailed", a.getFileName(), e.getMessage()), e);
            }
        });
    }

    /** common + 平台包中所有文件的大小（相对路径 → 字节数）。 */
    public Map<String, Long> fileSizes(String platformId) {
        Map<String, Long> out = new LinkedHashMap<>();
        commonArchive().ifPresent(a -> addFiles(a, out));
        platformArchive(platformId).ifPresent(a -> addFiles(a, out));
        return out;
    }

    /** 把 common 与平台包中选中的文件解到本机目录（保持相对路径）。 */
    public void extract(String platformId, java.util.function.Predicate<String> filter, Path dir) {
        for (Optional<Path> archive : List.of(commonArchive(), platformArchive(platformId))) {
            if (archive.isEmpty() || entries(archive.get()).stream().noneMatch(e -> !e.directory() && filter.test(e.path()))) {
                continue;
            }
            verify(archive.get());
            try {
                TarIndex.extract(archive.get(), filter, dir);
            } catch (IOException e) {
                throw new IllegalStateException(I18n.t("payload.readFailed", archive.get().getFileName(), e.getMessage()), e);
            }
        }
    }

    private void addFiles(Path archive, Map<String, Long> out) {
        for (TarEntry e : entries(archive)) {
            if (!e.directory()) {
                out.put(e.path(), e.size());
            }
        }
    }

    /** SHA256SUMS 中记录的校验和（相对 packageHome 的路径 → hex）。 */
    public Map<String, String> checksums() {
        Map<String, String> c = checksums;
        if (c != null) {
            return c;
        }
        c = new LinkedHashMap<>();
        if (packageHome != null) {
            Path sums = packageHome.resolve("SHA256SUMS");
            if (Files.isRegularFile(sums)) {
                try {
                    for (String line : Files.readAllLines(sums, StandardCharsets.UTF_8)) {
                        String l = line.trim();
                        int sp = l.indexOf(' ');
                        if (sp > 0) {
                            String file = l.substring(sp).trim();
                            if (file.startsWith("*")) {
                                file = file.substring(1);
                            }
                            c.put(file.replace('\\', '/'), l.substring(0, sp).toLowerCase());
                        }
                    }
                } catch (IOException e) {
                    throw new IllegalStateException(I18n.t("payload.sumsReadFailed", e.getMessage()), e);
                }
            }
        }
        checksums = c;
        return c;
    }

    /** payload 的期望校验和；SHA256SUMS 中没有记录时为空（开发环境）。 */
    public Optional<String> expectedChecksum(Path archive) {
        return Optional.ofNullable(checksums().get("payload/" + archive.getFileName()));
    }

    /**
     * 校验本地 payload 完整性；没有记录时视为通过。
     *
     * @throws IllegalStateException 校验和不一致
     */
    public void verify(Path archive) {
        if (verified.containsKey(archive)) {
            return;
        }
        Optional<String> expected = expectedChecksum(archive);
        if (expected.isPresent()) {
            String actual = sha256(archive);
            if (!actual.equalsIgnoreCase(expected.get())) {
                throw new IllegalStateException(I18n.t("payload.checksumMismatch", archive.getFileName(), expected.get(), actual));
            }
        }
        verified.put(archive, true);
    }

    public static String sha256(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException(I18n.t("payload.checksumFailed", file, e.getMessage()), e);
        }
    }
}
