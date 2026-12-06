package org.slackerdb.installer.framework.check;

import org.slackerdb.installer.framework.config.Sizes;
import org.slackerdb.installer.framework.engine.InstallMarker;
import org.slackerdb.installer.framework.engine.PlanContext;
import org.slackerdb.installer.framework.target.Target;
import org.slackerdb.installer.framework.target.TargetPaths;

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

    /** F-CHK-10：节点平台等于 deployment.platform，且安装包中有该平台的 payload。引擎自动加入。 */
    public static BuiltinCheck platform() {
        return pre("os.platform", "操作系统与架构", Severity.ERROR, always(), ctx -> {
            String actual = ctx.platform().id();
            String expected = ctx.deployment().getPlatform();
            if (expected != null && !expected.equals(actual)) {
                return CheckResult.fail(actual, "所有节点必须是 deployment.platform 指定的平台 " + expected);
            }
            if (ctx.payload().packageHome().isPresent() && ctx.payload().platformArchive(actual).isEmpty()) {
                return CheckResult.fail("安装包中没有 " + actual + " 的程序文件",
                        "安装包包含的平台：" + ctx.payload().availablePlatforms() + "；请使用包含该平台的安装包");
            }
            return CheckResult.pass(actual);
        });
    }

    /** F-CHK-11：安装目录规则（与 {@code Steps.ensureInstallDir} 相同）。 */
    public static BuiltinCheck installDir() {
        return pre("dir.install", "安装目录", Severity.ERROR, always(), ctx -> checkInstallDir(ctx, ctx.installDir()));
    }

    public static CheckResult checkInstallDir(CheckContext ctx, String dir) {
        Target t = ctx.target();
        if (TargetPaths.isRoot(dir)) {
            return CheckResult.fail(dir, "不能安装到根目录");
        }
        if (!t.exists(dir)) {
            return t.isWritable(dir) ? CheckResult.pass("目录不存在，将新建")
                    : CheckResult.fail("无法创建 " + dir, "父目录不可写；请换一个目录，或先以 root 创建该目录并授权给 " + t.user());
        }
        if (!t.isDirectory(dir)) {
            return CheckResult.fail(dir + " 已存在且不是目录", "请换一个目录");
        }
        Optional<InstallMarker> marker = InstallMarker.read(t, dir);
        if (marker.isPresent()) {
            String p = marker.get().getPlatform();
            if (p != null && !p.equals(ctx.platform().id())) {
                return CheckResult.fail("已有 " + p + " 平台的安装", "平台与本次不同，请换一个目录");
            }
            if (!t.isWritable(dir)) {
                return CheckResult.fail("目录不可写", "请把 " + dir + " 授权给 " + t.user());
            }
            String v = marker.get().getVersion();
            return CheckResult.pass("已有本程序安装" + (v == null ? "" : "（" + v + "）") + "，将覆盖程序文件");
        }
        if (!t.list(dir).isEmpty()) {
            return CheckResult.fail("目录非空，且不是本程序的安装目录",
                    "为避免误覆盖，请换一个目录或先清空它（没有 " + InstallMarker.FILE + " 标记）");
        }
        return t.isWritable(dir) ? CheckResult.pass("空目录") : CheckResult.fail("目录不可写", "请把 " + dir + " 授权给 " + t.user());
    }

    /** F-CHK-12：目录（或最近的已存在上级）可写。 */
    public static BuiltinCheck dirWritable(String dir) {
        return pre("dir.writable", "目录可写：" + dir, Severity.ERROR, always(), ctx -> ctx.target().isWritable(dir)
                ? CheckResult.pass("可写")
                : CheckResult.fail("不可写", "请把 " + dir + "（或其上级目录）授权给 " + ctx.target().user()));
    }

    /** F-CHK-13：剩余空间。 */
    public static BuiltinCheck diskSpace(String dir, long bytes) {
        return diskSpace(dir, ctx -> bytes);
    }

    /** 按 payload 大小乘以系数检查安装目录的剩余空间。 */
    public static BuiltinCheck diskSpaceForPayload(double factor) {
        return new BuiltinCheck("disk.space", "安装目录剩余空间", Phase.PRE, Severity.ERROR, always(), ctx -> {
            long need = (long) (new PlanContext(ctx.runtime(), ctx.spec()).payloadSize() * factor);
            return spaceResult(ctx, ctx.installDir(), need);
        });
    }

    public static BuiltinCheck diskSpace(String dir, Function<CheckContext, Long> bytes) {
        return pre("disk.space", "剩余空间：" + dir, Severity.ERROR, always(),
                ctx -> spaceResult(ctx, dir, bytes.apply(ctx)));
    }

    private static CheckResult spaceResult(CheckContext ctx, String dir, long need) {
        long free = ctx.probe().freeSpaceBytes(dir);
        if (free < 0) {
            return CheckResult.fail("无法获取剩余空间", "请确认 df 命令可用");
        }
        String actual = "剩余 " + Sizes.human(free) + "，需要 " + Sizes.human(need);
        return free >= need ? CheckResult.pass(actual) : CheckResult.fail(actual, "请清理空间或换一个目录");
    }

    /** F-CHK-14：物理内存。 */
    public static BuiltinCheck memory(long bytes) {
        return pre("mem.total", "物理内存", Severity.WARN, always(), ctx -> {
            long total = ctx.probe().totalMemoryBytes();
            if (total < 0) {
                return CheckResult.fail("无法获取内存大小", null);
            }
            String actual = Sizes.human(total) + "，建议 ≥ " + Sizes.human(bytes);
            return total >= bytes ? CheckResult.pass(actual) : CheckResult.fail(actual, "内存不足可能影响性能或导致启动失败");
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
        return pre("port.free", "端口空闲", Severity.ERROR, always(), ctx -> {
            List<Integer> busy = new ArrayList<>();
            List<Integer> all = ports.apply(ctx);
            for (Integer p : all) {
                if (p != null && ctx.probe().isPortListening(p)) {
                    busy.add(p);
                }
            }
            return busy.isEmpty() ? CheckResult.pass("端口 " + all + " 空闲")
                    : CheckResult.fail("端口 " + busy + " 已被占用", "请换用其他端口，或停止占用端口的程序");
        });
    }

    /** F-CHK-16：命令存在。 */
    public static BuiltinCheck commandExists(String... commands) {
        return pre("cmd.exists", "必需命令：" + String.join(", ", commands), Severity.ERROR, always(), ctx -> {
            List<String> missing = new ArrayList<>();
            for (String c : commands) {
                if (!ctx.probe().commandExists(c)) {
                    missing.add(c);
                }
            }
            return missing.isEmpty() ? CheckResult.pass("都已安装")
                    : CheckResult.fail("缺少 " + missing, "请先安装这些命令");
        });
    }

    /** F-CHK-17：glibc 最低版本（仅 Linux）。 */
    public static BuiltinCheck glibc(String minVersion) {
        return pre("os.glibc", "glibc 版本", Severity.ERROR, c -> c.platform().isLinux(), ctx -> {
            Optional<String> v = ctx.probe().glibcVersion();
            if (v.isEmpty()) {
                return CheckResult.fail("未检测到 glibc", "需要 glibc " + minVersion + " 或更高（不支持 musl 等其他 C 库）");
            }
            return compareVersions(v.get(), minVersion) >= 0 ? CheckResult.pass(v.get())
                    : CheckResult.fail(v.get(), "需要 glibc " + minVersion + " 或更高，请升级操作系统");
        });
    }

    /** F-CHK-18：打开文件数上限。 */
    public static BuiltinCheck ulimitNofile(long min) {
        return pre("ulimit.nofile", "打开文件数上限", Severity.WARN, c -> c.platform().isPosix(), ctx -> {
            OptionalLong n = ctx.probe().openFilesLimit();
            if (n.isEmpty()) {
                return CheckResult.fail("无法获取", null);
            }
            String actual = n.getAsLong() == Long.MAX_VALUE ? "unlimited" : Long.toString(n.getAsLong());
            return n.getAsLong() >= min ? CheckResult.pass(actual)
                    : CheckResult.fail("当前 " + actual + "，建议 ≥ " + min,
                    "通过 systemd 托管时服务会使用 LimitNOFILE；手工启动时请调整 ulimit -n");
        });
    }

    /** F-CHK-19：/tmp 是否 noexec。 */
    public static BuiltinCheck tmpNoexec() {
        return pre("tmp.noexec", "/tmp 可执行", Severity.WARN, c -> c.platform().isPosix(), ctx ->
                ctx.probe().isNoexec("/tmp")
                        ? CheckResult.fail("/tmp 挂载了 noexec", "原生库解压到 /tmp 会失败；请为程序单独设置临时目录")
                        : CheckResult.pass("正常"));
    }

    /** F-CHK-20：SELinux 是否 enforcing。 */
    public static BuiltinCheck selinux() {
        return pre("selinux.enforcing", "SELinux", Severity.WARN, c -> c.platform().isLinux(), ctx -> {
            Optional<String> m = ctx.probe().selinuxMode();
            if (m.isEmpty()) {
                return CheckResult.pass("未启用");
            }
            return m.get().equalsIgnoreCase("Enforcing")
                    ? CheckResult.fail("Enforcing", "SELinux 可能阻止服务访问安装目录或端口；如遇问题请调整策略")
                    : CheckResult.pass(m.get());
        });
    }

    /** F-CHK-22：权限级别（INFO），说明是否会生成 root 脚本。 */
    public static BuiltinCheck privilege() {
        return pre("privilege", "权限", Severity.INFO, always(), ctx -> {
            var p = ctx.target().privilege();
            return p.canElevate() ? CheckResult.pass(p.label())
                    : CheckResult.fail(p.label(), "需要 root/管理员的操作（服务注册等）会写入脚本，完成后由您手工执行");
        });
    }

    /** F-CHK-23：从节点到某地址的 TCP 连通性。 */
    public static BuiltinCheck tcpReachable(String host, int port) {
        return tcpReachable(host + ":" + port, ctx -> host, ctx -> port);
    }

    public static BuiltinCheck tcpReachable(String label, Function<CheckContext, String> host,
                                            Function<CheckContext, Integer> port) {
        return pre("net.tcp", "网络连通：" + label, Severity.ERROR, always(), ctx -> {
            String h = host.apply(ctx);
            int p = port.apply(ctx);
            return ctx.probe().canConnect(h, p, 5) ? CheckResult.pass("可连接")
                    : CheckResult.fail("无法连接 " + h + ":" + p, "请检查网络、防火墙和对端服务");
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
                return "节点时钟同步";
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
                        out.add(new AbstractMap.SimpleEntry<>(e.getKey(), CheckResult.fail("无法获取时间", null)));
                        continue;
                    }
                    long skew = Math.abs(remote - (t0 + t1) / 2);
                    // date +%s 只有秒级精度
                    long tolerance = maxSkew.toMillis() + 1000;
                    String actual = "与安装机相差约 " + skew / 1000 + " 秒";
                    out.add(new AbstractMap.SimpleEntry<>(e.getKey(), skew <= tolerance ? CheckResult.pass(actual)
                            : CheckResult.fail(actual, "请配置 NTP/chrony 时间同步")));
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
