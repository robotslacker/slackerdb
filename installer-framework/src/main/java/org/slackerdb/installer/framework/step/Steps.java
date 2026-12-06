package org.slackerdb.installer.framework.step;

import org.slackerdb.installer.framework.config.KvConf;
import org.slackerdb.installer.framework.config.Sizes;
import org.slackerdb.installer.framework.engine.InstallMarker;
import org.slackerdb.installer.framework.engine.PlanContext;
import org.slackerdb.installer.framework.journal.WritePolicy;
import org.slackerdb.installer.framework.payload.PayloadStore;
import org.slackerdb.installer.framework.payload.TarEntry;
import org.slackerdb.installer.framework.service.ServiceSpec;
import org.slackerdb.installer.framework.target.ExecResult;
import org.slackerdb.installer.framework.target.LocalTarget;
import org.slackerdb.installer.framework.target.PathKind;
import org.slackerdb.installer.framework.target.Target;
import org.slackerdb.installer.framework.target.TargetPaths;

import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 通用步骤库（F-STP-01..12）。全部幂等、自动记账、只通过 Target 操作。
 *
 * <p>路径参数可以是绝对路径，也可以是相对安装目录的路径。</p>
 */
public final class Steps {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private Steps() {
    }

    static String abs(PlanContext ctx, String path) {
        return TargetPaths.isAbsolute(path) ? TargetPaths.normalize(path) : ctx.installPath(path);
    }

    static String abs(StepContext ctx, String path) {
        return TargetPaths.isAbsolute(path) ? TargetPaths.normalize(path) : ctx.installPath(path);
    }

    /** 用 lambda 写一个简单步骤。 */
    public static Step of(String id, String description, Consumer<StepContext> body) {
        return new Step() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public String describe(PlanContext ctx) {
                return description;
            }

            @Override
            public void execute(StepContext ctx) {
                body.accept(ctx);
            }
        };
    }

    // ------------------------------------------------------------------ 目录

    /** F-STP-01：确保目录存在；{@link PathKind#DATA} 受红线保护。 */
    public static Step ensureDir(String path, PathKind kind) {
        return new Step() {
            @Override
            public String id() {
                return "dir.ensure";
            }

            @Override
            public String describe(PlanContext ctx) {
                return (kind == PathKind.DATA ? "准备数据目录 " : "准备目录 ") + abs(ctx, path);
            }

            @Override
            public void execute(StepContext ctx) {
                ctx.files().mkdirs(abs(ctx, path), kind);
            }
        };
    }

    /** F-STP-02：按安装目录规则准备 {@code deployment.installDir}。 */
    public static Step ensureInstallDir() {
        return new Step() {
            @Override
            public String id() {
                return "installdir.ensure";
            }

            @Override
            public String describe(PlanContext ctx) {
                return "准备安装目录 " + ctx.installDir();
            }

            @Override
            public void execute(StepContext ctx) {
                String dir = ctx.installDir();
                Target t = ctx.target();
                if (!t.exists(dir)) {
                    ctx.files().mkdirs(dir, PathKind.PROGRAM);
                    ctx.log().info("新建安装目录 {}", dir);
                } else if (!t.isDirectory(dir)) {
                    throw new StepException(dir + " 已存在且不是目录");
                } else {
                    Optional<InstallMarker> marker = InstallMarker.read(t, dir);
                    if (marker.isPresent()) {
                        String p = marker.get().getPlatform();
                        if (p != null && !p.equals(ctx.platform().id())) {
                            throw new StepException(dir + " 中已有 " + p + " 平台的安装，与本次平台 "
                                    + ctx.platform().id() + " 不同，请换一个目录");
                        }
                        ctx.log().info("{} 中已有安装（{}），将覆盖程序文件", dir, marker.get().getVersion());
                    } else if (!t.list(dir).isEmpty()) {
                        throw new StepException(dir + " 非空，且不是本程序的安装目录（没有 " + InstallMarker.FILE
                                + "）。为避免误覆盖，请换一个目录或先清空它");
                    }
                }
                ctx.files().mkdirs(TargetPaths.join(dir, ".install"), PathKind.PROGRAM);
            }
        };
    }

    // ------------------------------------------------------------------ payload

    /** F-STP-03：上传并解压 common 与平台 payload，按所选组件裁剪。 */
    public static Step deployPayload() {
        return new DeployPayload();
    }

    static final class DeployPayload extends Step {

        @Override
        public String id() {
            return "payload.deploy";
        }

        @Override
        public String describe(PlanContext ctx) {
            long size = ctx.payloadSize();
            return "解压程序文件" + (size > 0 ? "（约 " + Sizes.human(size) + "）" : "") + "，按所选组件裁剪";
        }

        @Override
        public void execute(StepContext ctx) {
            PayloadStore store = ctx.payload();
            String platform = ctx.platform().id();
            List<Path> archives = new ArrayList<>();
            store.commonArchive().ifPresent(archives::add);
            Path plat = store.platformArchive(platform).orElse(null);
            if (plat == null) {
                throw new StepException("安装包中没有平台 " + platform + " 的 payload（payload/" + platform
                        + ".tar.gz）。安装包包含的平台：" + store.availablePlatforms());
            }
            archives.add(plat);
            Target t = ctx.target();
            String dir = ctx.installDir();
            for (Path a : archives) {
                if (ctx.abortRequested()) {
                    throw new StepException("用户中止");
                }
                store.verify(a);
                if (t instanceof LocalTarget) {
                    extract(t, a.toAbsolutePath().toString(), dir);
                } else {
                    String remote = TargetPaths.join(dir, ".install/" + a.getFileName());
                    ctx.log().info("上传 {}（{}）", a.getFileName(), Sizes.human(a.toFile().length()));
                    t.upload(a, remote);
                    try {
                        verifyRemote(t, remote, store.expectedChecksum(a).orElseGet(() -> PayloadStore.sha256(a)));
                        extract(t, remote, dir);
                    } finally {
                        t.delete(remote);
                    }
                }
                ctx.log().info("已解压 {}", a.getFileName());
            }
            prune(ctx, archives);
        }

        private static void extract(Target t, String archive, String dir) {
            List<String> cmd = new ArrayList<>(List.of("tar", "-xzf", archive, "-C", dir));
            if (t.platform().isPosix()) {
                cmd.add(1, "--no-same-owner");
            }
            ExecResult r = t.exec(cmd, Duration.ofMinutes(30));
            if (!r.ok()) {
                throw new StepException(r.describeFailure("解压 " + TargetPaths.fileName(archive) + " 失败"));
            }
        }

        private static void verifyRemote(Target t, String remote, String expected) {
            ExecResult r = t.execShell("(sha256sum " + remote + " 2>/dev/null || shasum -a 256 " + remote + ")"
                    + " | awk '{print $1}'", Duration.ofMinutes(10));
            String actual = r.firstLine();
            if (!r.ok() || !actual.equalsIgnoreCase(expected)) {
                throw new StepException("上传后的 " + TargetPaths.fileName(remote) + " 校验和不一致（期望 " + expected
                        + "，实际 " + actual + "），网络传输可能出错，请重试");
            }
        }

        private static void prune(StepContext ctx, List<Path> archives) {
            if (ctx.componentManifest().isEmpty()) {
                return;
            }
            List<String> files = new ArrayList<>();
            Set<String> dirs = new LinkedHashSet<>();
            for (Path a : archives) {
                for (TarEntry e : ctx.payload().entries(a)) {
                    if (e.directory()) {
                        dirs.add(e.path());
                    } else {
                        files.add(e.path());
                    }
                }
            }
            Map<String, List<String>> overlaps = ctx.componentManifest().overlaps(files);
            if (!overlaps.isEmpty()) {
                ctx.log().warn("组件清单有误：{} 个文件同时属于多个组件（按清单中先出现的组件处理），例如 {}",
                        overlaps.size(), overlaps.entrySet().iterator().next());
            }
            List<String> prune = ctx.componentManifest().filesToPrune(files, ctx.components());
            if (prune.isEmpty()) {
                return;
            }
            Target t = ctx.target();
            String dir = ctx.installDir();
            List<String> abs = prune.stream().map(p -> TargetPaths.join(dir, p)).toList();
            if (t instanceof LocalTarget) {
                for (String p : abs) {
                    t.delete(p);
                }
            } else {
                for (int i = 0; i < abs.size(); i += 200) {
                    List<String> cmd = new ArrayList<>(List.of("rm", "-f", "--"));
                    cmd.addAll(abs.subList(i, Math.min(abs.size(), i + 200)));
                    t.exec(cmd, Duration.ofMinutes(5)).orThrow("裁剪未选组件的文件");
                }
            }
            // 删除因裁剪变空的目录（只删 payload 中出现过、且其中文件全部被裁剪的目录）
            Set<String> kept = new HashSet<>(files);
            kept.removeAll(prune);
            List<String> emptyDirs = new ArrayList<>();
            for (String d : dirs) {
                boolean hasKept = kept.stream().anyMatch(f -> f.startsWith(d + "/"));
                if (!hasKept) {
                    emptyDirs.add(d);
                }
            }
            emptyDirs.sort(Comparator.comparingInt(String::length).reversed());
            for (String d : emptyDirs) {
                String p = TargetPaths.join(dir, d);
                if (t.isDirectory(p) && t.list(p).isEmpty()) {
                    t.delete(p);
                }
            }
            ctx.log().info("已裁剪未选组件的文件 {} 个", prune.size());
        }
    }

    // ------------------------------------------------------------------ 配置

    /** F-STP-04：渲染 classpath 模板到目标路径。 */
    public static Step renderTemplate(String resource, String dest, Function<StepContext, Map<String, ?>> vars,
                                      WritePolicy policy) {
        return new Step() {
            @Override
            public String id() {
                return "template.render";
            }

            @Override
            public String describe(PlanContext ctx) {
                return "生成 " + abs(ctx, dest);
            }

            @Override
            public void execute(StepContext ctx) {
                String content = ctx.renderTemplate(resource, vars == null ? Map.of() : vars.apply(ctx));
                boolean written = ctx.files().write(abs(ctx, dest), content, policy);
                ctx.log().info(written ? "已生成 {}" : "{} 已存在，保留不变", abs(ctx, dest));
            }
        };
    }

    /** F-STP-05：修改 key=value 配置文件中的指定键，保留注释和顺序；文件不存在时新建。 */
    public static Step editConf(String path, Function<StepContext, Map<String, String>> changes) {
        return new Step() {
            @Override
            public String id() {
                return "conf.edit";
            }

            @Override
            public String describe(PlanContext ctx) {
                return "修改配置 " + abs(ctx, path);
            }

            @Override
            public void execute(StepContext ctx) {
                String p = abs(ctx, path);
                KvConf conf = ctx.target().exists(p) ? KvConf.parse(ctx.files().read(p)) : KvConf.empty();
                conf.setAll(changes.apply(ctx));
                ctx.files().write(p, conf.render(), WritePolicy.OVERWRITE);
                ctx.log().info("已更新 {}", p);
            }
        };
    }

    /** F-STP-06：写安装标记 {@code .installed}。 */
    public static Step writeMarker() {
        return new Step() {
            @Override
            public String id() {
                return "marker.write";
            }

            @Override
            public String describe(PlanContext ctx) {
                return "写入安装标记 " + InstallMarker.FILE;
            }

            @Override
            public void execute(StepContext ctx) {
                String dir = ctx.installDir();
                String now = LocalDateTime.now().toString();
                InstallMarker m = InstallMarker.read(ctx.target(), dir).orElseGet(InstallMarker::new);
                if (m.getInstalledAt() == null) {
                    m.setInstalledAt(now);
                }
                m.setUpdatedAt(now);
                m.setProduct(ctx.product().id());
                m.setVersion(ctx.product().version());
                m.setPlatform(ctx.platform().id());
                m.setComponents(new ArrayList<>(ctx.components()));
                ctx.files().write(InstallMarker.path(dir), m.render(), WritePolicy.OVERWRITE);
            }
        };
    }

    // ------------------------------------------------------------------ 服务

    /** F-STP-07：注册服务（存在则更新）；没有权限时写入 root 脚本。 */
    public static Step registerService(ServiceSpec spec) {
        return registerService(spec.name(), ctx -> spec);
    }

    public static Step registerService(String name, Function<StepContext, ServiceSpec> spec) {
        return new Step() {
            @Override
            public String id() {
                return "service.register";
            }

            @Override
            public String describe(PlanContext ctx) {
                return "注册服务 " + name;
            }

            @Override
            public void execute(StepContext ctx) {
                ctx.services().install(ctx, spec.apply(ctx));
            }
        };
    }

    public static Step unregisterService(String name) {
        return new Step() {
            @Override
            public String id() {
                return "service.unregister";
            }

            @Override
            public String describe(PlanContext ctx) {
                return "注销服务 " + name;
            }

            @Override
            public void execute(StepContext ctx) {
                ctx.services().uninstall(ctx, name);
            }
        };
    }

    /** F-STP-08：启动服务（已运行则重启）。 */
    public static Step startService(String name) {
        return new Step() {
            @Override
            public String id() {
                return "service.start";
            }

            @Override
            public String describe(PlanContext ctx) {
                return "启动服务 " + name;
            }

            @Override
            public void execute(StepContext ctx) {
                ctx.services().start(ctx, name);
            }
        };
    }

    public static Step stopService(String name) {
        return new Step() {
            @Override
            public String id() {
                return "service.stop";
            }

            @Override
            public String describe(PlanContext ctx) {
                return "停止服务 " + name;
            }

            @Override
            public void execute(StepContext ctx) {
                ctx.services().stop(ctx, name);
            }
        };
    }

    /** F-STP-09：在节点本机等待端口可连接（健康检查）。 */
    public static Step waitTcp(int port, Duration timeout) {
        return waitTcp(port, timeout, null);
    }

    /**
     * @param serviceName 失败时附带该服务最近 50 行日志；没有 root 权限（服务尚未注册）时跳过等待
     */
    public static Step waitTcp(int port, Duration timeout, String serviceName) {
        return new Step() {
            @Override
            public String id() {
                return "health.tcp";
            }

            @Override
            public String describe(PlanContext ctx) {
                return "等待端口 " + port + " 可连接（最多 " + timeout.toSeconds() + " 秒）";
            }

            @Override
            public void execute(StepContext ctx) {
                if (serviceName != null && !ctx.target().privilege().canElevate()) {
                    ctx.log().warn("服务 {} 需要您以 root 注册后才会启动，跳过健康检查", serviceName);
                    return;
                }
                long deadline = System.nanoTime() + timeout.toNanos();
                while (System.nanoTime() < deadline) {
                    if (ctx.abortRequested()) {
                        throw new StepException("用户中止");
                    }
                    if (ctx.probe().canConnect("127.0.0.1", port, 3)) {
                        ctx.log().info("端口 {} 已可连接", port);
                        return;
                    }
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new StepException("等待被中断");
                    }
                }
                String tail = serviceName == null ? "" : ctx.services().recentLog(ctx, serviceName, 50);
                throw new StepException("端口 " + port + " 在 " + timeout.toSeconds() + " 秒内没有就绪"
                        + (serviceName == null ? "" : "，请检查服务 " + serviceName + " 的日志")
                        + (tail.isEmpty() ? "" : "\n" + tail));
            }
        };
    }

    // ------------------------------------------------------------------ 命令

    /** F-STP-10：执行命令，失败即步骤失败。 */
    public static Step exec(String description, String... command) {
        return of("exec", description, ctx -> {
            ExecResult r = ctx.target().exec(List.of(command), Duration.ofMinutes(10));
            if (!r.ok()) {
                throw new StepException(r.describeFailure(description));
            }
        });
    }

    public static Step execPrivileged(String description, String... command) {
        return of("exec.privileged", description, ctx -> ctx.privileged(description, List.of(command)));
    }

    // ------------------------------------------------------------------ 移除

    /** F-STP-11：把目录改名移到 {@code toDir/<名称>-<时间戳>}，不物理删除。 */
    public static Step moveAside(String path, String toDir) {
        return new Step() {
            @Override
            public String id() {
                return "dir.moveAside";
            }

            @Override
            public String describe(PlanContext ctx) {
                return "把 " + abs(ctx, path) + " 移到 " + abs(ctx, toDir) + "/";
            }

            @Override
            public void execute(StepContext ctx) {
                String from = abs(ctx, path);
                if (!ctx.target().exists(from)) {
                    ctx.log().info("{} 不存在，跳过", from);
                    return;
                }
                String to = TargetPaths.join(abs(ctx, toDir),
                        TargetPaths.fileName(from) + "-" + LocalDateTime.now().format(STAMP));
                ctx.files().mkdirs(abs(ctx, toDir), PathKind.CONFIG);
                ctx.files().move(from, to);
                ctx.log().info("已移到 {}", to);
            }
        };
    }

    /**
     * F-STP-12：删除程序目录。只删除带 {@code .installed} 标记的目录，并保留其中登记为数据的路径
     * （包括以往运行登记在 {@code .install/data-paths} 中的）。
     */
    public static Step deleteInstallDir() {
        return new Step() {
            @Override
            public String id() {
                return "installdir.delete";
            }

            @Override
            public String describe(PlanContext ctx) {
                return "删除程序目录 " + ctx.installDir() + "（数据目录保留）";
            }

            @Override
            public void execute(StepContext ctx) {
                String dir = ctx.installDir();
                Target t = ctx.target();
                if (!t.exists(dir)) {
                    ctx.log().info("{} 不存在，跳过", dir);
                    return;
                }
                if (InstallMarker.read(t, dir).isEmpty()) {
                    throw new StepException(dir + " 没有 " + InstallMarker.FILE + " 标记，不是本程序的安装目录，拒绝删除");
                }
                ctx.journal().deleteKeepingProtected(t, dir, line -> ctx.log().info(line));
                if (t.exists(dir) && t.list(dir).isEmpty()) {
                    t.delete(dir);
                }
                ctx.log().info("已删除程序目录 {}", dir);
            }
        };
    }
}
