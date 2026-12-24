package org.slackerdb.dbinstall.actions;

import org.slackerdb.dbinstall.config.ConfFiles;
import org.slackerdb.dbinstall.config.DeskProfiles;
import org.slackerdb.dbinstall.config.KvEditor;
import org.slackerdb.dbinstall.model.Instance;
import org.slackerdb.dbinstall.model.Inventory;
import org.slackerdb.dbinstall.model.NodeLayout;
import org.slackerdb.dbinstall.model.SharedSettings;
import org.slackerdb.installer.ActionContext;
import org.slackerdb.installer.Messages;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 在一个节点上创建、删除、修改数据库实例。所有修改都通过 {@link ActionContext}，失败时框架撤销本次新建的内容；
 * 数据目录永远不删除（D11）。
 */
final class InstanceOps {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private InstanceOps() {
    }

    /**
     * 创建实例并注册、启动服务。同名实例已存在时：定义一致则跳过（可重复执行），不一致则失败，提示改用 alterDatabase。
     *
     * @return true 新建了；false 已存在且一致
     */
    static boolean create(ActionContext ctx, Instance want, SharedSettings shared) {
        NodeLayout l = new NodeLayout(ctx.installDir(), ctx.isWindows());
        checkMetadata(ctx, l, want, shared);
        Instance have = Inventory.read(ctx).get(want.name());
        if (have != null) {
            if (have.sameDefinition(want)) {
                ctx.log(Messages.get("action.db.exists", want.name()));
                return false;
            }
            throw new IllegalStateException(Messages.get("action.db.conflict", want.name()));
        }
        String serverJar = Jars.server(ctx, l);
        String proxyJar = want.proxyEnabled() ? Jars.proxy(ctx, l) : null;
        ctx.mkdirs(l.instanceDir(want.name()));
        ctx.mkdirs(l.logDir(want.name()));
        if (want.dataDir() != null) {
            ctx.createDataDirectory(want.dataDir());
        }
        if (want.type() == org.slackerdb.dbinstall.DbType.CLUSTER_LAKE && shared.metaType().isFile()) {
            // DuckDB 和 SQLite 不会自己建目录
            ctx.createDataDirectory(shared.metaDir(want.name()));
        }
        writePrivate(ctx, l.serverConf(want.name()), ConfFiles.serverConf(want, l, shared));
        if (want.proxyEnabled()) {
            ctx.writeText(l.proxyConf(want.name()), ConfFiles.proxyConf(want, l));
        }
        Map<String, String> env = env(want, shared);
        new InstanceServices.Server(want, l, serverJar, env, usesLocalSilo(ctx, l, want), true).execute(ctx);
        protectServiceEnv(ctx, l, want.serverService());
        if (want.proxyEnabled()) {
            new InstanceServices.Proxy(want, l, proxyJar, true).execute(ctx);
        }
        // instance.yaml 最后写：它存在就表示这个实例在本节点上创建完成
        ctx.writeText(l.instanceFile(want.name()),
                want.createdAt(LocalDateTime.now().withNano(0).toString()).render());
        ctx.log(Messages.get("action.db.created", want.name(), want.port()));
        return true;
    }

    /** 库的元数据库类型要与响应文件一致（否则会写出指向另一个元数据库的配置），需要的扩展要在本节点上。 */
    private static void checkMetadata(ActionContext ctx, NodeLayout l, Instance i, SharedSettings shared) {
        if (i.type() != org.slackerdb.dbinstall.DbType.CLUSTER_LAKE) {
            return;
        }
        if (!i.sameMetadataType(shared.metaType())) {
            throw new IllegalStateException(Messages.get("page.database.metadataType", i.name(),
                    i.metadataType() == null ? "postgres / quack" : i.metadataType().value(), shared.metaType().value()));
        }
        for (String ext : shared.metaType().extensions()) {
            if (!Jars.hasExtension(ctx, l, ext)) {
                throw new IllegalStateException(Messages.get("action.extensionMissing", ext, l.extensionsDir()));
            }
        }
    }

    /** 停止并注销服务，把实例配置移到 databases/.dropped/&lt;db&gt;-&lt;时间戳&gt;/。数据目录、共享存储上的数据都不动。 */
    static void drop(ActionContext ctx, Instance i) {
        NodeLayout l = new NodeLayout(ctx.installDir(), ctx.isWindows());
        if (i.proxyEnabled()) {
            ctx.unregisterService(i.proxyService());
        }
        ctx.unregisterService(i.serverService());
        String dropped = l.path(NodeLayout.DATABASES + "/" + NodeLayout.DROPPED);
        ctx.mkdirs(dropped);
        String to = l.path(NodeLayout.DATABASES + "/" + NodeLayout.DROPPED + "/" + i.name() + "-"
                + LocalDateTime.now().format(STAMP));
        ctx.move(l.instanceDir(i.name()), to);
        ctx.log(Messages.get("action.db.dropped", i.name(), to));
        if (i.dataDir() != null) {
            ctx.log(Messages.get("action.db.dataKept", i.dataDir()));
        }
    }

    /**
     * 修改实例：改写 conf（只改涉及的键，其他内容保留）、instance.yaml，重新注册服务（更新 JVM 参数），不重启。
     *
     * @return 是否有变化
     */
    static boolean alter(ActionContext ctx, Instance have, Instance want, SharedSettings shared) {
        NodeLayout l = new NodeLayout(ctx.installDir(), ctx.isWindows());
        checkMetadata(ctx, l, have, shared);
        Instance next = have.withChanges(want);
        if (next.sameDefinition(have)) {
            ctx.log(Messages.get("action.db.unchanged", have.name()));
            return false;
        }
        String serverJar = Jars.server(ctx, l);
        Map<String, String> changes = diff(ConfFiles.serverEntries(have, l, shared), ConfFiles.serverEntries(next, l, shared));
        String conf = l.serverConf(have.name());
        String text = ctx.exists(conf) ? ctx.readText(conf) : ConfFiles.serverConf(next, l, shared);
        writePrivate(ctx, conf, KvEditor.apply(text, changes));
        changes.forEach((k, v) -> ctx.log(Messages.get("action.db.changed", have.name(), k, v == null ? "-" : v)));
        String proxyConf = l.proxyConf(have.name());
        if (next.proxyEnabled()) {
            Map<String, String> pc = have.proxyEnabled()
                    ? diff(ConfFiles.proxyEntries(have, l), ConfFiles.proxyEntries(next, l))
                    : ConfFiles.proxyEntries(next, l);
            String ptext = ctx.exists(proxyConf) ? ctx.readText(proxyConf) : ConfFiles.proxyConf(next, l);
            ctx.writeText(proxyConf, KvEditor.apply(ptext, pc));
        }
        ctx.writeText(l.instanceFile(have.name()), next.createdAt(have.createdAt()).render());
        // 服务定义最后更新（环境变量里的 JVM 参数、代理的启停），不启动也不重启：修改在重启后生效
        new InstanceServices.Server(next, l, serverJar, env(next, shared), usesLocalSilo(ctx, l, next), false).execute(ctx);
        protectServiceEnv(ctx, l, next.serverService());
        if (next.proxyEnabled()) {
            new InstanceServices.Proxy(next, l, Jars.proxy(ctx, l), false).execute(ctx);
        } else if (have.proxyEnabled()) {
            ctx.unregisterService(have.proxyService());
        }
        return true;
    }

    private static boolean usesLocalSilo(ActionContext ctx, NodeLayout l, Instance i) {
        return i.type() == org.slackerdb.dbinstall.DbType.CLUSTER_LAKE && ctx.exists(l.siloLayout());
    }

    /** dbserver 服务的环境变量：cluster-lake 时带上 S3 凭据和 moraine 的 token。 */
    static Map<String, String> env(Instance i, SharedSettings shared) {
        return i.type() == org.slackerdb.dbinstall.DbType.CLUSTER_LAKE ? shared.serverEnv() : Map.of();
    }

    /** 本节点 dbdesk 的连接列表与 databases/ 对齐（6.1）。本节点没有配置 dbdesk 时不处理。 */
    static void syncDesk(ActionContext ctx, Collection<String> removed) {
        NodeLayout l = new NodeLayout(ctx.installDir(), ctx.isWindows());
        if (!ctx.exists(l.deskEnv())) {
            return;
        }
        String file = l.deskProfiles();
        String old = ctx.exists(file) ? ctx.readText(file) : null;
        if (old != null && !DeskProfiles.isValid(old)) {
            String backup = file + ".broken-" + LocalDateTime.now().format(STAMP);
            ctx.copy(file, backup);
            ctx.warn(Messages.get("action.desk.brokenProfiles", file, backup));
            old = null;
        }
        List<Instance> present = new ArrayList<>(Inventory.read(ctx).instances().values());
        String next = DeskProfiles.sync(old, present, removed);
        if (!next.equals(old)) {
            ctx.writeText(file, next);
            ctx.log(Messages.get("action.desk.synced", present.size()));
        }
    }

    /** 两组键值的差异：值变化或新增的键 → 新值；删除的键 → null。 */
    static Map<String, String> diff(Map<String, String> before, Map<String, String> after) {
        Map<String, String> out = new LinkedHashMap<>();
        after.forEach((k, v) -> {
            if (!Objects.equals(before.get(k), v)) {
                out.put(k, v);
            }
        });
        before.keySet().forEach(k -> {
            if (!after.containsKey(k)) {
                out.put(k, null);
            }
        });
        return out;
    }

    /** 可能含敏感值的文件（元数据库口令）：只允许运行用户读写。 */
    static void writePrivate(ActionContext ctx, String path, String content) {
        ctx.writeText(path, content);
        if (!ctx.isWindows()) {
            ctx.tryExec("chmod", "600", path);
        }
    }

    /** systemd 的环境变量文件里可能有 S3 凭据：只允许运行用户读写。 */
    static void protectServiceEnv(ActionContext ctx, NodeLayout l, String service) {
        String envFile = l.path("service/" + service + ".env");
        if (!ctx.isWindows() && ctx.exists(envFile)) {
            ctx.tryExec("chmod", "600", envFile);
        }
    }
}
