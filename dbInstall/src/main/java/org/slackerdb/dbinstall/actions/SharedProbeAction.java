package org.slackerdb.dbinstall.actions;

import org.slackerdb.dbinstall.model.NodeLayout;
import org.slackerdb.dbinstall.model.SharedSettings;
import org.slackerdb.installer.ActionContext;
import org.slackerdb.installer.Host;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 共享存储与元数据库探针（检查项 {@code shared.probe}，设计第 10 节）：程序复制完成后，在每个节点上
 * <b>用安装好的 JDK + dbserver 里的 DuckDB + 离线扩展</b>执行 {@code probe/SharedProbe.java}：
 * 加载扩展 → 向共享存储写入并读回探针文件 → 连接 DuckLake 元数据库（按类型，见 SharedProbe.java）。走的就是 dbserver 的真实运行路径，
 * 所以安装器不需要 S3 SDK。失败时本节点回滚。
 */
public class SharedProbeAction extends DbAction {

    public static final String PROBE_RESOURCE = "probe/SharedProbe.java";

    @Override
    public void init() {
        setId("SharedProbe");
        setDisplayName(msg("action.probe.name"));
    }

    @Override
    public boolean isEnabled() {
        return operation().installsProgram() && isCluster();
    }

    @Override
    public void execute(ActionContext ctx) {
        NodeLayout l = layout(ctx);
        SharedSettings shared = shared(ctx);
        if (!ctx.exists(l.java())) {
            throw new IllegalStateException(msg("action.probe.noJava", l.java()));
        }
        Map<String, String> env = new LinkedHashMap<>(shared.storageEnv());
        if (shared.metaPassword() != null && !shared.metaPassword().isEmpty()) {
            env.put("SLACKERDB_PROBE_META_PASSWORD", shared.metaPassword());
        }
        Host.ExecOutput out = JavaProbe.run(ctx, l, PROBE_RESOURCE, Jars.server(ctx, l), env, l.extensionsDir(), shared.root(),
                shared.metaType().value(), shared.probeLocation(), ctx.node(), UUID.randomUUID().toString());
        String text = (out.stdout() + "\n" + out.stderr()).trim();
        if (!out.ok() || !out.stdout().contains("PROBE_OK")) {
            throw new IllegalStateException(msg("action.probe.failed", ctx.node(), text));
        }
        ctx.log(msg("action.probe.ok", shared.root(), shared.isS3() ? "S3" : msg("storage.fs"),
                shared.metaType().value()));
    }

    public static String resource(String name) {
        try (InputStream in = SharedProbeAction.class.getClassLoader().getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException(name + " not found on classpath");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 节点名在探针文件名中的写法（与 SharedProbe.java 一致）。 */
    public static String probeFileName(String node) {
        return node.replaceAll("[^A-Za-z0-9_.-]", "_") + ".parquet";
    }
}
