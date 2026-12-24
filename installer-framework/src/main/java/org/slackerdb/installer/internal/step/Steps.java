package org.slackerdb.installer.internal.step;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.config.KvConf;
import org.slackerdb.installer.internal.config.Sizes;
import org.slackerdb.installer.internal.engine.Engine;
import org.slackerdb.installer.internal.engine.InstallMarker;
import org.slackerdb.installer.internal.engine.PlanContext;
import org.slackerdb.installer.internal.journal.WritePolicy;
import org.slackerdb.installer.internal.payload.PayloadStore;
import org.slackerdb.installer.internal.payload.TarEntry;
import org.slackerdb.installer.internal.service.ServiceSpec;
import org.slackerdb.installer.internal.target.ExecResult;
import org.slackerdb.installer.internal.target.LocalTarget;
import org.slackerdb.installer.internal.target.PathKind;
import org.slackerdb.installer.internal.target.Target;
import org.slackerdb.installer.internal.target.TargetException;
import org.slackerdb.installer.internal.target.TargetPaths;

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
                return (kind == PathKind.DATA ? I18n.t("step.prepareDataDir") : I18n.t("step.prepareDir")) + abs(ctx, path);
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
                return I18n.t("step.prepareInstallDir", ctx.installDir());
            }

            @Override
            public void execute(StepContext ctx) {
                String dir = ctx.installDir();
                Target t = ctx.target();
                if (!t.exists(dir)) {
                    ctx.files().mkdirs(dir, PathKind.PROGRAM);
                    ctx.log().info(I18n.t("step.newInstallDir"), dir);
                } else if (!t.isDirectory(dir)) {
                    throw new StepException(I18n.t("common.notDirectory", dir));
                } else {
                    Optional<InstallMarker> marker = InstallMarker.read(t, dir);
                    if (marker.isPresent()) {
                        String p = marker.get().getPlatform();
                        if (p != null && !p.equals(ctx.platform().id())) {
                            throw new StepException(I18n.t("step.otherPlatform", dir, p, ctx.platform().id()));
                        }
                        String product = marker.get().getProduct();
                        if (product != null && !product.equals(ctx.product().id())) {
                            throw new StepException(I18n.t("step.otherProduct", dir, product, ctx.product().id()));
                        }
                        ctx.log().info(I18n.t("step.overwrite"), dir, marker.get().getVersion());
                    } else if (!t.list(dir).isEmpty()) {
                        throw new StepException(I18n.t("step.foreignDir", dir, InstallMarker.FILE));
                    }
                }
                ctx.files().mkdirs(TargetPaths.join(dir, ".install"), PathKind.PROGRAM);
            }
        };
    }

    // ------------------------------------------------------------------ payload

    /** F-STP-03：上传并解压 common 与平台 payload，按所选组件裁剪。 */
    public static Step deployPayload() {
        return deployPayload(List.of());
    }

    /** @param extra 除 {@code ctx.components()} 外，这个节点还要安装的（内部）组件 */
    public static Step deployPayload(List<String> extra) {
        return new DeployPayload(extra);
    }

    static final class DeployPayload extends Step {

        private final List<String> extra;

        DeployPayload(List<String> extra) {
            this.extra = List.copyOf(extra);
        }

        @Override
        public String id() {
            return "payload.deploy";
        }

        @Override
        public String describe(PlanContext ctx) {
            long size = ctx.payloadSize();
            return I18n.t("step.deploy.describe", (size > 0 ? I18n.t("step.deploy.size", Sizes.human(size)) : ""));
        }

        @Override
        public void execute(StepContext ctx) {
            PayloadStore store = ctx.payload();
            String platform = ctx.platform().id();
            List<Path> archives = new ArrayList<>();
            store.commonArchive().ifPresent(archives::add);
            Path plat = store.platformArchive(platform).orElse(null);
            if (plat == null) {
                throw new StepException(I18n.t("step.deploy.noPayload", platform, platform, store.availablePlatforms()));
            }
            archives.add(plat);
            Target t = ctx.target();
            String dir = ctx.installDir();
            for (Path a : archives) {
                if (ctx.abortRequested()) {
                    throw new StepException(I18n.t("common.aborted"));
                }
                store.verify(a);
                if (t instanceof LocalTarget) {
                    extract(t, a.toAbsolutePath().toString(), dir);
                } else {
                    String remote = TargetPaths.join(dir, ".install/" + a.getFileName());
                    ctx.log().info(I18n.t("step.deploy.upload"), a.getFileName(), Sizes.human(a.toFile().length()));
                    t.upload(a, remote);
                    try {
                        verifyRemote(t, remote, store.expectedChecksum(a).orElseGet(() -> PayloadStore.sha256(a)));
                        extract(t, remote, dir);
                    } finally {
                        t.delete(remote);
                    }
                }
                ctx.log().info(I18n.t("step.deploy.extracted"), a.getFileName());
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
                throw new StepException(r.describeFailure(I18n.t("step.deploy.extractFailed", TargetPaths.fileName(archive))));
            }
        }

        private static void verifyRemote(Target t, String remote, String expected) {
            String actual;
            try {
                actual = t.sha256(remote);
            } catch (RuntimeException e) {
                actual = e.getMessage();
            }
            if (!actual.equalsIgnoreCase(expected)) {
                throw new StepException(I18n.t("step.deploy.uploadMismatch", TargetPaths.fileName(remote), expected, actual));
            }
        }

        private void prune(StepContext ctx, List<Path> archives) {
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
                ctx.log().warn(I18n.t("step.deploy.overlap"),
                        overlaps.size(), overlaps.entrySet().iterator().next());
            }
            List<String> prune = ctx.componentManifest().filesToPrune(files,
                    java.util.stream.Stream.concat(ctx.components().stream(), extra.stream()).toList());
            if (prune.isEmpty()) {
                return;
            }
            Target t = ctx.target();
            String dir = ctx.installDir();
            List<String> abs = prune.stream().map(p -> TargetPaths.join(dir, p)).toList();
            try {
                t.deleteFiles(abs);
            } catch (RuntimeException e) {
                throw new StepException(I18n.t("step.deploy.trim") + ": " + e.getMessage(), e);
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
            ctx.log().info(I18n.t("step.deploy.trimmed"), prune.size());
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
                return I18n.t("action.template.describe", abs(ctx, dest));
            }

            @Override
            public void execute(StepContext ctx) {
                String content = ctx.renderTemplate(resource, vars == null ? Map.of() : vars.apply(ctx));
                boolean written = ctx.files().write(abs(ctx, dest), content, policy);
                ctx.log().info(written ? I18n.t("step.generated") : I18n.t("step.keptExisting"), abs(ctx, dest));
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
                return I18n.t("action.editConfig.describe", abs(ctx, path));
            }

            @Override
            public void execute(StepContext ctx) {
                String p = abs(ctx, path);
                KvConf conf = ctx.target().exists(p) ? KvConf.parse(ctx.files().read(p)) : KvConf.empty();
                conf.setAll(changes.apply(ctx));
                ctx.files().write(p, conf.render(), WritePolicy.OVERWRITE);
                ctx.log().info(I18n.t("step.updated"), p);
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
                return I18n.t("step.marker.describe", InstallMarker.FILE);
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
                return I18n.t("step.service.register", name);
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
                return I18n.t("step.service.unregister", name);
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
                return I18n.t("step.service.start", name);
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
                return I18n.t("step.service.stop", name);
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
                return I18n.t("step.waitPort.describe", port, timeout.toSeconds());
            }

            @Override
            public void execute(StepContext ctx) {
                if (serviceName != null && !ctx.target().privilege().canElevate()) {
                    ctx.log().warn(I18n.t("step.waitPort.skipped"), serviceName);
                    return;
                }
                long deadline = System.nanoTime() + timeout.toNanos();
                while (System.nanoTime() < deadline) {
                    if (ctx.abortRequested()) {
                        throw new StepException(I18n.t("common.aborted"));
                    }
                    if (ctx.probe().canConnect("127.0.0.1", port, 3)) {
                        ctx.log().info(I18n.t("step.waitPort.ready"), port);
                        return;
                    }
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new StepException(I18n.t("step.waitPort.interrupted"));
                    }
                }
                String tail = serviceName == null ? "" : ctx.services().recentLog(ctx, serviceName, 50);
                throw new StepException(I18n.t("step.waitPort.timeout", port, timeout.toSeconds(), (serviceName == null ? "" : I18n.t("step.waitPort.checkLog", serviceName)), (tail.isEmpty() ? "" : "\n" + tail)));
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
                return I18n.t("step.move.describe", abs(ctx, path), abs(ctx, toDir));
            }

            @Override
            public void execute(StepContext ctx) {
                String from = abs(ctx, path);
                if (!ctx.target().exists(from)) {
                    ctx.log().info(I18n.t("step.notExistSkip"), from);
                    return;
                }
                String to = TargetPaths.join(abs(ctx, toDir),
                        TargetPaths.fileName(from) + "-" + LocalDateTime.now().format(STAMP));
                ctx.files().mkdirs(abs(ctx, toDir), PathKind.CONFIG);
                ctx.files().move(from, to);
                ctx.log().info(I18n.t("step.moved"), to);
            }
        };
    }

    /** 卸载时没有权限注销服务（命令已写入脚本）：此时不能删除程序目录和数据，服务还在用它们。 */
    public static final String UNINSTALL_DEFERRED = "uninstall.deferred";

    /**
     * 卸载：停止并注销安装时登记的服务（{@code .install/services}；Windows 另外扫描 {@code service/*.exe}）。
     * 没有权限时命令写入 root 脚本，并标记后续的删除步骤跳过。
     */
    public static Step uninstallServices() {
        return new Step() {
            @Override
            public String id() {
                return "service.uninstallAll";
            }

            @Override
            public String describe(PlanContext ctx) {
                return I18n.t("step.uninstallServices.describe");
            }

            @Override
            public void execute(StepContext ctx) {
                String dir = ctx.installDir();
                Target t = ctx.target();
                if (t.exists(dir) && InstallMarker.read(t, dir).isEmpty()) {
                    throw new StepException(I18n.t("step.removeInstall.refuse", dir, InstallMarker.FILE));
                }
                // 后注册的先停：后面的服务可能依赖前面的（例如数据库依赖存储服务）
                Set<Engine.ServiceRef> refs = new LinkedHashSet<>(Engine.readServices(t, dir).reversed());
                if (ctx.platform().isWindows() && t.isDirectory(ctx.installPath("service"))) {
                    for (String f : t.list(ctx.installPath("service"))) {
                        if (f.endsWith(".exe")) {
                            refs.add(new Engine.ServiceRef(f.substring(0, f.length() - 4), "winsw"));
                        }
                    }
                }
                if (refs.isEmpty()) {
                    ctx.log().info(I18n.t("step.uninstallServices.none"));
                    return;
                }
                if (!t.privilege().canElevate()) {
                    ctx.vars().put(UNINSTALL_DEFERRED, Boolean.TRUE);
                }
                for (Engine.ServiceRef r : refs) {
                    var manager = ctx.runtime().serviceManager(r.managerId());
                    if (manager.isEmpty()) {
                        ctx.log().warn(I18n.t("step.uninstallServices.noManager"), r.name(), r.managerId());
                        continue;
                    }
                    try {
                        manager.get().stop(ctx, r.name());
                    } catch (StepException e) {
                        ctx.log().warn(I18n.t("step.uninstallServices.stopFailed"), r.name(), e.getMessage());
                    }
                    manager.get().uninstall(ctx, r.name());
                }
            }
        };
    }

    /** 卸载：按策略处理登记为数据的目录（{@code .install/data-paths}）。默认保留。 */
    public static Step removeData(boolean remove) {
        return new Step() {
            @Override
            public String id() {
                return "data.remove";
            }

            @Override
            public String describe(PlanContext ctx) {
                return I18n.t(remove ? "step.removeData.describeRemove" : "step.removeData.describeKeep");
            }

            @Override
            public void execute(StepContext ctx) {
                Target t = ctx.target();
                String dir = ctx.installDir();
                List<String> paths = Engine.readDataPaths(t, dir);
                if (paths.isEmpty()) {
                    return;
                }
                if (!remove) {
                    paths.forEach(p -> ctx.log().info(I18n.t("step.removeData.kept"), p));
                    return;
                }
                if (Boolean.TRUE.equals(ctx.vars().get(UNINSTALL_DEFERRED))) {
                    ctx.log().warn(I18n.t("step.removeData.deferred"));
                    return;
                }
                for (String p : paths) {
                    if (!TargetPaths.isAbsolute(p) || TargetPaths.isRoot(p)
                            || TargetPaths.isSameOrUnder(dir, p) && !TargetPaths.normalize(dir).equals(TargetPaths.normalize(p))) {
                        throw new StepException(I18n.t("step.removeData.refuse", p));
                    }
                    if (t.isLink(p)) {
                        // 链接只删除链接本身，不碰指向的内容
                        t.delete(p);
                    } else if (t.exists(p)) {
                        t.deleteRecursive(p);
                    }
                    ctx.log().info(I18n.t("step.removeData.removed"), p);
                }
            }
        };
    }

    /**
     * F-STP-12：删除程序目录。只删除带 {@code .installed} 标记的目录，并保留其中登记为数据的路径
     * （包括以往运行登记在 {@code .install/data-paths} 中的）。
     */
    public static Step deleteInstallDir() {
        return deleteInstallDir(false);
    }

    /**
     * @param dataRemoved 数据目录是否已在前面被删除；只影响计划里的说明文字
     */
    public static Step deleteInstallDir(boolean dataRemoved) {
        return new Step() {
            @Override
            public String id() {
                return "installdir.delete";
            }

            @Override
            public String describe(PlanContext ctx) {
                return I18n.t(dataRemoved ? "step.removeInstall.describeRemoved" : "step.removeInstall.describe",
                        ctx.installDir());
            }

            @Override
            public void execute(StepContext ctx) {
                String dir = ctx.installDir();
                Target t = ctx.target();
                if (!t.exists(dir)) {
                    ctx.log().info(I18n.t("step.notExistSkip"), dir);
                    return;
                }
                if (InstallMarker.read(t, dir).isEmpty()) {
                    throw new StepException(I18n.t("step.removeInstall.refuse", dir, InstallMarker.FILE));
                }
                if (Boolean.TRUE.equals(ctx.vars().get(UNINSTALL_DEFERRED))) {
                    ctx.log().warn(I18n.t("step.removeInstall.deferred"), dir);
                    return;
                }
                ctx.journal().deleteKeepingProtected(t, dir, line -> ctx.log().info(line));
                if (t.exists(dir) && t.list(dir).isEmpty()) {
                    try {
                        t.delete(dir);
                    } catch (TargetException e) {
                        // 内容已经删完；目录本身由 root 预先建好（上级目录不可写）或是挂载点，留下空目录
                        ctx.log().info(I18n.t("step.removeInstall.emptyKept"), dir);
                        return;
                    }
                }
                ctx.log().info(I18n.t("step.removeInstall.done"), dir);
            }
        };
    }
}
