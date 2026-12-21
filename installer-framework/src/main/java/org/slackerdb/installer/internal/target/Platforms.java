package org.slackerdb.installer.internal.target;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 平台注册表：内置 linux-x64、linux-aarch64、windows-x64，产品可通过 {@code Registry.platform(...)} 追加。 */
public final class Platforms {

    private static final Map<String, Platform> KNOWN = new ConcurrentHashMap<>();

    static {
        register(Platform.LINUX_X64);
        register(Platform.LINUX_AARCH64);
        register(Platform.WINDOWS_X64);
    }

    private Platforms() {
    }

    public static void register(Platform platform) {
        KNOWN.put(platform.id(), platform);
    }

    public static Optional<Platform> lookup(String id) {
        return Optional.ofNullable(id == null ? null : KNOWN.get(id));
    }

    /** 已注册平台；未注册但格式合法的标识也能解析（用于开发机上的 macos-* 等）。 */
    public static Platform require(String id) {
        return lookup(id).orElseGet(() -> Platform.of(id));
    }

    /** 支持的最低 Windows 主版本号：Windows 10 / Server 2016 起都是 10.x（Windows 11 仍报告 10.0）。 */
    public static final int MIN_WINDOWS_MAJOR = 10;

    /**
     * Windows 版本是否满足要求（{@link #MIN_WINDOWS_MAJOR}）。版本未知（空串、无法解析）时按满足处理，
     * 由后续操作报出真实错误。
     */
    public static boolean isSupportedWindows(String osVersion) {
        if (osVersion == null || osVersion.isBlank()) {
            return true;
        }
        String major = osVersion.strip().split("\\.")[0];
        try {
            return Integer.parseInt(major) >= MIN_WINDOWS_MAJOR;
        } catch (NumberFormatException e) {
            return true;
        }
    }

    public static List<Platform> all() {
        List<Platform> list = new ArrayList<>(KNOWN.values());
        list.sort((a, b) -> a.id().compareTo(b.id()));
        return list;
    }
}
