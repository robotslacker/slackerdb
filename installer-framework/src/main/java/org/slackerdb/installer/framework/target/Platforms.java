package org.slackerdb.installer.framework.target;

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

    public static List<Platform> all() {
        List<Platform> list = new ArrayList<>(KNOWN.values());
        list.sort((a, b) -> a.id().compareTo(b.id()));
        return list;
    }
}
