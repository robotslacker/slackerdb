package org.slackerdb.installer.internal.check;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.config.Sizes;
import org.slackerdb.installer.internal.engine.InstallMarker;
import org.slackerdb.installer.internal.engine.PlanContext;
import org.slackerdb.installer.internal.target.Platforms;
import org.slackerdb.installer.internal.target.Target;
import org.slackerdb.installer.internal.target.TargetPaths;
import org.slackerdb.installer.internal.target.WindowsPaths;

import java.time.Duration;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 内置检查（F-CHK-10..23）。级别可以调整：{@code Checks.memory(16L << 30).severity(Severity.ERROR)}。
 */
public final class Checks {

    private Checks() {
    }

    /** 内置检查的实现：可调整级别。 */
    public static final class BuiltinCheck implements Check {
        private final String id;
        private final String description;
        private final Phase phase;
        private final Severity severity;
        private final Predicate<CheckContext> applies;
        private final Function<CheckContext, CheckResult> body;

        BuiltinCheck(String id, String description, Phase phase, Severity severity,
                     Predicate<CheckContext> applies, Function<CheckContext, CheckResult> body) {
            this.id = id;
            this.description = description;
            this.phase = phase;
            this.severity = severity;
            this.applies = applies;
            this.body = body;
        }

        /** 调整级别。 */
        public BuiltinCheck severity(Severity s) {
            return new BuiltinCheck(id, description, phase, s, applies, body);
        }

        /** 调整阶段。 */
        public BuiltinCheck phase(Phase p) {
            return new BuiltinCheck(id, description, p, severity, applies, body);
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public String description() {
            return description;
        }

        @Override
        public Phase phase() {
            return phase;
        }

        @Override
        public Severity severity() {
            return severity;
        }

        @Override
        public boolean appliesTo(CheckContext ctx) {
            return applies.test(ctx);
        }

        @Override
        public CheckResult run(CheckContext ctx) {
            return body.apply(ctx);
        }
    }

    /** 用 lambda 定义检查。 */
    public static BuiltinCheck of(String id, String description, Severity severity,
                                  Function<CheckContext, CheckResult> body) {
        return new BuiltinCheck(id, description, Phase.PRE, severity, c -> true, body);
    }

    private static BuiltinCheck pre(String id, String desc, Severity s, Predicate<CheckContext> applies,
                                    Function<CheckContext, CheckResult> body) {
        return new BuiltinCheck(id, desc, Phase.PRE, s, applies, body);
    }

    private static Predicate<CheckContext> always() {
        return c -> true;
    }

    // ------------------------------------------------------------------

    /** F-CHK-10：Windows 是 10 / Server 2016 或更高；节点平台等于 deployment.platform，且安装包中有该平台的 payload。引擎自动加入。 */
    public static BuiltinCheck platform() {
        return pre("os.platform", I18n.t("check.platform.title"), Severity.ERROR, always(), ctx -> {
            String actual = ctx.platform().id();
            if (ctx.platform().isWindows() && !Platforms.isSupportedWindows(ctx.target().osVersion())) {
                return CheckResult.fail(actual + " " + ctx.target().osVersion(), I18n.t("check.platform.oldWindows"));
            }
            String expected = ctx.deployment().getPlatform();
            if (expected != null && !expected.equals(actual)) {
                return CheckResult.fail(actual, I18n.t("check.platform.mismatch", expected));
            }
            if (ctx.payload().packageHome().isPresent() && ctx.payload().platformArchive(actual).isEmpty()) {
                return CheckResult.fail(I18n.t("check.platform.noPayload", actual),
                        I18n.t("check.platform.hint", ctx.payload().availablePlatforms()));
            }
            return CheckResult.pass(actual);
        });
    }

    /** F-CHK-11：安装目录规则（与 {@code Steps.ensureInstallDir} 相同）。 */
    public static BuiltinCheck installDir() {
        return pre("dir.install", I18n.t("page.target.dir"), Severity.ERROR, always(), ctx -> {
            CheckResult windows = checkWindowsPaths(ctx);
            return windows != null ? windows : checkInstallDir(ctx.target(), ctx.installDir(), ctx.platform().id(), ctx.product().id());
        });
    }

    /**
     * 管理类操作（{@code InstallPage.isProgramInstall() == false}）用：安装目录必须已有本产品同平台的安装，并且可写。
     */
    public static BuiltinCheck existingInstall() {
        return pre("dir.installed", I18n.t("check.existingInstall.title"), Severity.ERROR, always(), ctx -> {
            Target t = ctx.target();
            String dir = ctx.installDir();
            Optional<InstallMarker> marker = t.isDirectory(dir) ? InstallMarker.read(t, dir) : Optional.empty();
            if (marker.isEmpty()) {
                return CheckResult.fail(I18n.t("check.existingInstall.none", dir), I18n.t("check.existingInstall.hint"));
            }
            String product = marker.get().getProduct();
            if (product != null && !product.equals(ctx.product().id())) {
                return CheckResult.fail(I18n.t("check.installDir.otherProduct", product), I18n.t("check.existingInstall.hint"));
            }
            String p = marker.get().getPlatform();
            if (p != null && !p.equals(ctx.platform().id())) {
                return CheckResult.fail(I18n.t("check.installDir.otherPlatform", p), I18n.t("check.installDir.otherPlatformHint"));
            }
            if (!t.isWritable(dir)) {
                return CheckResult.fail(I18n.t("check.installDir.notWritable"), I18n.t("check.installDir.grant", dir, t.user()));
            }
            String v = marker.get().getVersion();
            return CheckResult.pass(I18n.t("check.existingInstall.ok", v == null ? "" : v));
        });
    }

    /** Windows 专有限制：保留名与非法字符、MAX_PATH、安装目录本身是联接点/符号链接。不适用或没有问题返回 null。 */
    private static CheckResult checkWindowsPaths(CheckContext ctx) {
        if (!ctx.platform().isWindows()) {
            return null;
        }
        String dir = ctx.installDir();
        List<String> problems = WindowsPaths.problems(dir);
        if (!problems.isEmpty()) {
            return CheckResult.fail(dir, I18n.t("check.installDir.winName", problems.getFirst().replaceFirst("^[a-z]+:", "")));
        }
        PlanContext plan = new PlanContext(ctx.runtime(), ctx.spec());
        int longest = 0;
        String longestPath = null;
        for (String rel : ctx.payload().fileSizes(ctx.platform().id()).keySet()) {
            for (String seg : rel.split("/")) {
                String seg0 = WindowsPaths.segmentProblem(seg);
                if (seg0 != null) {
                    return CheckResult.fail(rel, I18n.t("check.installDir.winPayloadName", rel));
                }
            }
            if (rel.length() > longest) {
                longest = rel.length();
                longestPath = rel;
            }
        }
        if (longestPath != null && WindowsPaths.tooLong(plan.installDir(), longest)) {
            return CheckResult.fail(I18n.t("check.installDir.winTooLong", plan.installDir().length() + 1 + longest, WindowsPaths.MAX_PATH),
                    I18n.t("check.installDir.winTooLongHint", longestPath));
        }
        if (ctx.target().exists(dir) && ctx.target().isLink(dir)) {
            return CheckResult.fail(dir, I18n.t("check.installDir.link"));
        }
        return null;
    }

    public static CheckResult checkInstallDir(Target t, String dir, String platformId) {
        return checkInstallDir(t, dir, platformId, null);
    }

    public static CheckResult checkInstallDir(Target t, String dir, String platformId, String productId) {
        if (TargetPaths.isRoot(dir)) {
            return CheckResult.fail(dir, I18n.t("check.installDir.root"));
        }
        if (!t.exists(dir)) {
            return t.isWritable(dir) ? CheckResult.pass(I18n.t("check.installDir.willCreate"))
                    : CheckResult.fail(I18n.t("check.installDir.cannotCreate", dir), I18n.t("check.installDir.parentNotWritable", t.user()));
        }
        if (!t.isDirectory(dir)) {
            return CheckResult.fail(I18n.t("common.notDirectory", dir), I18n.t("check.installDir.chooseOther"));
        }
        Optional<InstallMarker> marker = InstallMarker.read(t, dir);
        if (marker.isPresent()) {
            String p = marker.get().getPlatform();
            if (p != null && !p.equals(platformId)) {
                return CheckResult.fail(I18n.t("check.installDir.otherPlatform", p), I18n.t("check.installDir.otherPlatformHint"));
            }
            String product = marker.get().getProduct();
            if (productId != null && product != null && !product.equals(productId)) {
                return CheckResult.fail(I18n.t("check.installDir.otherProduct", product), I18n.t("check.installDir.otherProductHint"));
            }
            if (!t.isWritable(dir)) {
                return CheckResult.fail(I18n.t("check.installDir.notWritable"), I18n.t("check.installDir.grant", dir, t.user()));
            }
            String v = marker.get().getVersion();
            return CheckResult.pass(I18n.t("check.installDir.existing", (v == null ? "" : I18n.t("common.paren", v))));
        }
        if (!t.list(dir).isEmpty()) {
            return CheckResult.fail(I18n.t("check.installDir.foreign"),
                    I18n.t("check.installDir.foreignHint", InstallMarker.FILE));
        }
        return t.isWritable(dir) ? CheckResult.pass(I18n.t("check.installDir.empty")) : CheckResult.fail(I18n.t("check.installDir.notWritable"), I18n.t("check.installDir.grant", dir, t.user()));
    }

    /** F-CHK-12：目录（或最近的已存在上级）可写。 */
    public static BuiltinCheck dirWritable(String dir) {
        return pre("dir.writable", I18n.t("check.dataWritable.title", dir), Severity.ERROR, always(), ctx -> ctx.target().isWritable(dir)
                ? CheckResult.pass(I18n.t("check.writable"))
                : CheckResult.fail(I18n.t("check.notWritable"), I18n.t("check.dataWritable.hint", dir, ctx.target().user())));
    }

    /** F-CHK-13：剩余空间。 */
    public static BuiltinCheck diskSpace(String dir, long bytes) {
        return diskSpace(dir, ctx -> bytes);
    }

    /** 按 payload 大小乘以系数检查安装目录的剩余空间。 */
    public static BuiltinCheck diskSpaceForPayload(double factor) {
        return new BuiltinCheck("disk.space", I18n.t("check.installDisk.title"), Phase.PRE, Severity.ERROR, always(), ctx -> {
            long need = (long) (new PlanContext(ctx.runtime(), ctx.spec()).payloadSize() * factor);
            return spaceResult(ctx, ctx.installDir(), need);
        });
    }

    public static BuiltinCheck diskSpace(String dir, Function<CheckContext, Long> bytes) {
        return pre("disk.space", I18n.t("check.disk.titleFor", dir), Severity.ERROR, always(),
                ctx -> spaceResult(ctx, dir, bytes.apply(ctx)));
    }

    private static CheckResult spaceResult(CheckContext ctx, String dir, long need) {
        long free = ctx.probe().freeSpaceBytes(dir);
        if (free < 0) {
            return CheckResult.fail(I18n.t("check.disk.unknown"), I18n.t("check.disk.hintDf"));
        }
        String actual = I18n.t("check.disk.actual", Sizes.human(free), Sizes.human(need));
        return free >= need ? CheckResult.pass(actual) : CheckResult.fail(actual, I18n.t("check.disk.hint"));
    }

    /** F-CHK-14：物理内存。 */
    public static BuiltinCheck memory(long bytes) {
        return pre("mem.total", I18n.t("check.memory.title"), Severity.WARN, always(), ctx -> {
            long total = ctx.probe().totalMemoryBytes();
            if (total < 0) {
                return CheckResult.fail(I18n.t("check.memory.unknown"), null);
            }
            String actual = I18n.t("check.memory.actual", Sizes.human(total), Sizes.human(bytes));
            return total >= bytes ? CheckResult.pass(actual) : CheckResult.fail(actual, I18n.t("check.memory.hint"));
        });
    }

    /** F-CHK-15：端口未被监听。 */
    public static BuiltinCheck portFree(int... ports) {
        List<Integer> list = new ArrayList<>();
        for (int p : ports) {
            list.add(p);
        }
        return portFree(ctx -> list);
    }

    public static BuiltinCheck portFree(Function<CheckContext, List<Integer>> ports) {
        return pre("port.free", I18n.t("check.port.title"), Severity.ERROR, always(), ctx -> {
            List<Integer> busy = new ArrayList<>();
            List<Integer> all = ports.apply(ctx);
            for (Integer p : all) {
                if (p != null && ctx.probe().isPortListening(p)) {
                    busy.add(p);
                }
            }
            return busy.isEmpty() ? CheckResult.pass(I18n.t("check.port.free", all))
                    : CheckResult.fail(I18n.t("check.port.busy", busy), I18n.t("check.port.hint"));
        });
    }

    /** F-CHK-16：命令存在。 */
    public static BuiltinCheck commandExists(String... commands) {
        return pre("cmd.exists", I18n.t("check.commands.title", String.join(", ", commands)), Severity.ERROR, always(), ctx -> {
            List<String> missing = new ArrayList<>();
            for (String c : commands) {
                if (!ctx.probe().commandExists(c)) {
                    missing.add(c);
                }
            }
            return missing.isEmpty() ? CheckResult.pass(I18n.t("check.commands.allPresent"))
                    : CheckResult.fail(I18n.t("check.commands.missing", missing), I18n.t("check.commands.hint"));
        });
    }

    /** F-CHK-17：glibc 最低版本（仅 Linux）。 */
    public static BuiltinCheck glibc(String minVersion) {
        return pre("os.glibc", I18n.t("check.glibc.title"), Severity.ERROR, c -> c.platform().isLinux(), ctx -> {
            Optional<String> v = ctx.probe().glibcVersion();
            if (v.isEmpty()) {
                return CheckResult.fail(I18n.t("check.glibc.notFound"), I18n.t("check.glibc.hintMusl", minVersion));
            }
            return compareVersions(v.get(), minVersion) >= 0 ? CheckResult.pass(v.get())
                    : CheckResult.fail(v.get(), I18n.t("check.glibc.hint", minVersion));
        });
    }

    /** F-CHK-18：打开文件数上限。 */
    public static BuiltinCheck ulimitNofile(long min) {
        return pre("ulimit.nofile", I18n.t("check.nofile.title"), Severity.WARN, c -> c.platform().isPosix(), ctx -> {
            OptionalLong n = ctx.probe().openFilesLimit();
            if (n.isEmpty()) {
                return CheckResult.fail(I18n.t("check.unavailable"), null);
            }
            String actual = n.getAsLong() == Long.MAX_VALUE ? "unlimited" : Long.toString(n.getAsLong());
            return n.getAsLong() >= min ? CheckResult.pass(actual)
                    : CheckResult.fail(I18n.t("check.nofile.actual", actual, min),
                    I18n.t("check.nofile.hintSystemd"));
        });
    }

    /** F-CHK-19：/tmp 是否 noexec。 */
    public static BuiltinCheck tmpNoexec() {
        return pre("tmp.noexec", I18n.t("check.tmpExec.title"), Severity.WARN, c -> c.platform().isPosix(), ctx ->
                ctx.probe().isNoexec("/tmp")
                        ? CheckResult.fail(I18n.t("check.tmpExec.noexec"), I18n.t("check.tmpExec.hint"))
                        : CheckResult.pass(I18n.t("check.ok")));
    }

    /** F-CHK-20：SELinux 是否 enforcing。 */
    public static BuiltinCheck selinux() {
        return pre("selinux.enforcing", "SELinux", Severity.WARN, c -> c.platform().isLinux(), ctx -> {
            Optional<String> m = ctx.probe().selinuxMode();
            if (m.isEmpty()) {
                return CheckResult.pass(I18n.t("check.selinux.disabled"));
            }
            return m.get().equalsIgnoreCase("Enforcing")
                    ? CheckResult.fail("Enforcing", I18n.t("check.selinux.hint"))
                    : CheckResult.pass(m.get());
        });
    }

    /** F-CHK-22：权限级别（INFO），说明是否会生成 root 脚本。 */
    public static BuiltinCheck privilege() {
        return pre("privilege", I18n.t("check.privilege.title"), Severity.INFO, always(), ctx -> {
            var p = ctx.target().privilege();
            return p.canElevate() ? CheckResult.pass(p.label())
                    : CheckResult.fail(p.label(), I18n.t("check.privilege.hint"));
        });
    }

    /** F-CHK-23：从节点到某地址的 TCP 连通性。 */
    public static BuiltinCheck tcpReachable(String host, int port) {
        return tcpReachable(host + ":" + port, ctx -> host, ctx -> port);
    }

    public static BuiltinCheck tcpReachable(String label, Function<CheckContext, String> host,
                                            Function<CheckContext, Integer> port) {
        return pre("net.tcp", I18n.t("check.tcp.titleFor", label), Severity.ERROR, always(), ctx -> {
            String h = host.apply(ctx);
            int p = port.apply(ctx);
            return ctx.probe().canConnect(h, p, 5) ? CheckResult.pass(I18n.t("check.tcp.reachable"))
                    : CheckResult.fail(I18n.t("check.tcp.cannotConnect", h, p), I18n.t("check.tcp.hintPeer"));
        });
    }

    /** F-CHK-21：节点之间的时钟偏差（集群检查）。 */
    public static ClusterCheck timeSync(Duration maxSkew) {
        return new ClusterCheck() {
            @Override
            public String id() {
                return "time.sync";
            }

            @Override
            public String description() {
                return I18n.t("check.clock.title");
            }

            @Override
            public Severity severity() {
                return Severity.WARN;
            }

            @Override
            public List<Map.Entry<String, CheckResult>> run(Map<String, Target> targets) {
                List<Map.Entry<String, CheckResult>> out = new ArrayList<>();
                for (Map.Entry<String, Target> e : targets.entrySet()) {
                    long t0 = System.currentTimeMillis();
                    long remote = e.getValue().probe().epochMillis();
                    long t1 = System.currentTimeMillis();
                    if (remote < 0) {
                        out.add(new AbstractMap.SimpleEntry<>(e.getKey(), CheckResult.fail(I18n.t("check.clock.unknown"), null)));
                        continue;
                    }
                    long skew = Math.abs(remote - (t0 + t1) / 2);
                    // date +%s 只有秒级精度
                    long tolerance = maxSkew.toMillis() + 1000;
                    String actual = I18n.t("check.clock.skew", skew / 1000);
                    out.add(new AbstractMap.SimpleEntry<>(e.getKey(), skew <= tolerance ? CheckResult.pass(actual)
                            : CheckResult.fail(actual, I18n.t("check.clock.hint"))));
                }
                return out;
            }
        };
    }

    /** 比较点分版本号。 */
    public static int compareVersions(String a, String b) {
        String[] x = a.split("\\.");
        String[] y = b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? parseInt(x[i]) : 0;
            int q = i < y.length ? parseInt(y[i]) : 0;
            if (p != q) {
                return Integer.compare(p, q);
            }
        }
        return 0;
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s.replaceAll("\\D.*", ""));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
