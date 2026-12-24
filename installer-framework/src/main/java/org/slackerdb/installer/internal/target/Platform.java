package org.slackerdb.installer.internal.target;

import org.slackerdb.installer.internal.i18n.I18n;
import java.util.Locale;
import java.util.Objects;

/**
 * 目标平台：操作系统 + CPU 架构，标识形如 {@code linux-x64}。
 *
 * <p>标识同时也是安装包里 payload 的文件名（{@code payload/<id>.tar.gz}）。
 * 发布者资源目录用另一套平台名（{@code resource/linux_amd64/} 等，见 pack.sh）。内置平台见 {@link Platforms}，产品可以注册新平台。</p>
 *
 * @param id   平台标识，例如 {@code linux-x64}
 * @param os   操作系统：{@code linux} / {@code windows} / {@code macos}
 * @param arch 架构：{@code x64} / {@code aarch64} / …
 */
public record Platform(String id, String os, String arch) {

    public static final Platform LINUX_X64 = new Platform("linux-x64", "linux", "x64");
    public static final Platform LINUX_AARCH64 = new Platform("linux-aarch64", "linux", "aarch64");
    public static final Platform WINDOWS_X64 = new Platform("windows-x64", "windows", "x64");

    public Platform {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(os, "os");
        Objects.requireNonNull(arch, "arch");
    }

    /** 由 {@code <os>-<arch>} 形式的标识构造（不查注册表）。 */
    public static Platform of(String id) {
        int dash = id.indexOf('-');
        if (dash <= 0 || dash == id.length() - 1) {
            throw new IllegalArgumentException(I18n.t("platform.badId", id));
        }
        return new Platform(id, id.substring(0, dash), id.substring(dash + 1));
    }

    public static Platform of(String id, String os, String arch) {
        return new Platform(id, os, arch);
    }

    public boolean isWindows() {
        return "windows".equals(os);
    }

    public boolean isLinux() {
        return "linux".equals(os);
    }

    /** 非 Windows 平台都按 POSIX shell 处理。 */
    public boolean isPosix() {
        return !isWindows();
    }

    /** 把 JVM 的 {@code os.name}/{@code os.arch} 或 {@code uname -s}/{@code uname -m} 归一化为平台。 */
    public static Platform detect(String osName, String archName) {
        String o = osName.toLowerCase(Locale.ROOT);
        String os;
        if (o.contains("win")) {
            os = "windows";
        } else if (o.contains("linux")) {
            os = "linux";
        } else if (o.contains("mac") || o.contains("darwin")) {
            os = "macos";
        } else {
            os = o.replaceAll("[^a-z0-9]", "");
        }
        String a = archName.toLowerCase(Locale.ROOT);
        String arch = switch (a) {
            case "amd64", "x86_64", "x64" -> "x64";
            case "aarch64", "arm64" -> "aarch64";
            default -> a.replaceAll("[^a-z0-9_]", "");
        };
        return Platforms.lookup(os + "-" + arch).orElse(new Platform(os + "-" + arch, os, arch));
    }

    /** 运行安装器这台机器的平台。 */
    public static Platform local() {
        return detect(System.getProperty("os.name"), System.getProperty("os.arch"));
    }

    @Override
    public String toString() {
        return id;
    }
}
