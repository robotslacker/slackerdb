package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.config.Sizes;
import org.slackerdb.installer.internal.flow.HostImpl;
import org.slackerdb.installer.internal.target.SystemProbe;
import org.slackerdb.installer.internal.target.TargetPaths;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;

/**
 * 常用的安装前检查。参数可以是字面值，也可以是变量 key（如 {@code "db.port"}、{@code "install.dir"}，
 * 后者取每个节点自己的程序目录）。
 *
 * <pre>
 * addCheck(Checks.diskSpace("install.dir", "2GB"));
 * addCheck(Checks.diskSpace("db.dataDir", "10GB").warnOnly());
 * addCheck(Checks.portFree("db.port"));
 * addCheck(Checks.memory("8GB"));          // 内存默认就是 WARN
 * addCheck(Checks.glibc("2.28"));
 * </pre>
 */
public final class Checks {

    private Checks() {
    }

    /** 用一个函数定义检查。 */
    public static SystemCheck of(String id, String description, Function<Host, Result> check) {
        SystemCheck c = new SystemCheck() {
            @Override
            public Result check(Host host) {
                return check.apply(host);
            }
        };
        c.setId(id);
        c.setDescription(description);
        return c;
    }

    private static String value(SystemCheck c, String literalOrKey) {
        if (literalOrKey == null) {
            return null;
        }
        String v = c.getString(literalOrKey);
        return v != null ? v : literalOrKey;
    }

    private static SystemProbe probe(Host h) {
        return ((HostImpl) h).target().probe();
    }

    /** 目录（或最近的已存在上级）所在磁盘的剩余空间。 */
    public static SystemCheck diskSpace(String dirOrKey, String size) {
        long need = Sizes.parse(size);
        if (need < 0) {
            throw new IllegalArgumentException(I18n.t("check.size.invalid", size));
        }
        SystemCheck[] self = new SystemCheck[1];
        self[0] = of("disk.space", I18n.t("check.disk.title"), h -> {
            String dir = SelectSoftwareTargetPage.DIR.equals(dirOrKey) ? h.installDir() : value(self[0], dirOrKey);
            long free = h.freeSpace(dir);
            if (free < 0) {
                return Result.error(I18n.t("check.disk.unknownFor", dir));
            }
            String actual = I18n.t("check.disk.actualFor", dir, Sizes.human(free), Sizes.human(need));
            return free >= need ? Result.info(actual) : Result.error(actual);
        });
        self[0].setHint(I18n.t("check.disk.hint"));
        return self[0];
    }

    /** 物理内存（默认 WARN）。 */
    public static SystemCheck memory(String size) {
        long need = Sizes.parse(size);
        SystemCheck c = of("mem.total", I18n.t("check.memory.title"), h -> {
            long total = h.totalMemory();
            if (total < 0) {
                return Result.error(I18n.t("check.memory.unknown"));
            }
            String actual = I18n.t("check.memory.actual", Sizes.human(total), Sizes.human(need));
            return total >= need ? Result.info(actual) : Result.error(actual);
        });
        c.setHint(I18n.t("check.memory.hint"));
        return c.warnOnly();
    }

    /** 端口没有被占用。 */
    public static SystemCheck portFree(String... portsOrKeys) {
        SystemCheck[] self = new SystemCheck[1];
        self[0] = of("port.free", I18n.t("check.port.title"), h -> {
            List<String> busy = new ArrayList<>();
            List<String> all = new ArrayList<>();
            for (String k : portsOrKeys) {
                String v = value(self[0], k);
                if (v == null || !v.matches("\\d+")) {
                    continue;
                }
                all.add(v);
                if (h.isPortInUse(Integer.parseInt(v))) {
                    busy.add(v);
                }
            }
            return busy.isEmpty() ? Result.info(I18n.t("check.port.free", all)) : Result.error(I18n.t("check.port.busy", busy));
        });
        self[0].setHint(I18n.t("check.port.hint"));
        return self[0];
    }

    /** 这些命令都已安装。 */
    public static SystemCheck commandExists(String... commands) {
        SystemCheck c = of("cmd.exists", I18n.t("check.commands.title", String.join(", ", commands)), h -> {
            List<String> missing = new ArrayList<>();
            for (String cmd : commands) {
                if (!h.commandExists(cmd)) {
                    missing.add(cmd);
                }
            }
            return missing.isEmpty() ? Result.info(I18n.t("check.commands.allPresent")) : Result.error(I18n.t("check.commands.missing", missing));
        });
        c.setHint(I18n.t("check.commands.hint"));
        return c;
    }

    /** glibc 最低版本（只在 Linux 上检查）。 */
    public static SystemCheck glibc(String minVersion) {
        SystemCheck c = of("os.glibc", I18n.t("check.glibc.title"), h -> {
            if (!h.isLinux()) {
                return Result.info(I18n.t("check.notApplicable"));
            }
            Optional<String> v = probe(h).glibcVersion();
            if (v.isEmpty()) {
                return Result.error(I18n.t("check.glibc.notFound"));
            }
            return org.slackerdb.installer.internal.check.Checks.compareVersions(v.get(), minVersion) >= 0
                    ? Result.info(v.get()) : Result.error(I18n.t("check.glibc.actual", v.get(), minVersion));
        });
        c.setHint(I18n.t("check.glibc.hintUpgrade", minVersion));
        return c;
    }

    /** 打开文件数上限（默认 WARN，只在 Linux/Unix 上检查）。 */
    public static SystemCheck ulimitNofile(long min) {
        SystemCheck c = of("ulimit.nofile", I18n.t("check.nofile.title"), h -> {
            if (h.isWindows()) {
                return Result.info(I18n.t("check.notApplicable"));
            }
            OptionalLong n = probe(h).openFilesLimit();
            if (n.isEmpty()) {
                return Result.error(I18n.t("check.unavailable"));
            }
            String actual = n.getAsLong() == Long.MAX_VALUE ? "unlimited" : Long.toString(n.getAsLong());
            return n.getAsLong() >= min ? Result.info(actual) : Result.error(I18n.t("check.nofile.actual", actual, min));
        });
        c.setHint(I18n.t("check.nofile.hintService"));
        return c.warnOnly();
    }

    /** SELinux 不是 Enforcing（默认 WARN）。 */
    public static SystemCheck selinux() {
        SystemCheck c = of("selinux.enforcing", "SELinux", h -> {
            if (!h.isLinux()) {
                return Result.info(I18n.t("check.notApplicable"));
            }
            Optional<String> m = probe(h).selinuxMode();
            if (m.isEmpty()) {
                return Result.info(I18n.t("check.selinux.disabled"));
            }
            return m.get().equalsIgnoreCase("Enforcing") ? Result.error("Enforcing") : Result.info(m.get());
        });
        c.setHint(I18n.t("check.selinux.hint"));
        return c.warnOnly();
    }

    /** 目录（或最近的已存在上级）可写。 */
    public static SystemCheck writable(String dirOrKey) {
        SystemCheck[] self = new SystemCheck[1];
        self[0] = of("dir.writable", I18n.t("check.writable.title"), h -> {
            String dir = value(self[0], dirOrKey);
            if (dir == null || !TargetPaths.isAbsolute(dir)) {
                return Result.error(I18n.t("check.writable.notAbsolute", dir));
            }
            return h.isWritable(dir) ? Result.info(I18n.t("check.writable.ok", dir)) : Result.error(I18n.t("check.writable.notWritable", dir, h.user()));
        });
        self[0].setHint(I18n.t("check.writable.hint"));
        return self[0];
    }

    /** 从目标机能连上某个地址（如外部元数据库、对象存储）。 */
    public static SystemCheck tcpReachable(String hostOrKey, String portOrKey) {
        SystemCheck[] self = new SystemCheck[1];
        self[0] = of("tcp.reachable", I18n.t("check.tcp.title"), h -> {
            String host = value(self[0], hostOrKey);
            String port = value(self[0], portOrKey);
            if (host == null || port == null || !port.matches("\\d+")) {
                return Result.info(I18n.t("check.tcp.notConfigured"));
            }
            return probe(h).canConnect(host, Integer.parseInt(port), 5)
                    ? Result.info(I18n.t("check.tcp.ok", host, port)) : Result.error(I18n.t("check.tcp.fail", host, port));
        });
        self[0].setHint(I18n.t("check.tcp.hint"));
        return self[0];
    }
}
