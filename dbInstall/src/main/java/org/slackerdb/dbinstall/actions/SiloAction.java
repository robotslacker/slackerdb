package org.slackerdb.dbinstall.actions;

import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.model.NodeLayout;
import org.slackerdb.dbinstall.model.SharedSettings;
import org.slackerdb.dbinstall.model.SiloSettings;
import org.slackerdb.installer.ActionContext;
import org.slackerdb.installer.Messages;
import org.slackerdb.installer.ServiceAction;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 在选中的节点上部署 silo：建数据目录，注册并启动服务 {@code slackerdb-silo}。数据目录登记为数据，回滚和卸载都不删除。
 * 这里只等端口打开；整个集群可用要等全部节点都启动，由 {@link SiloReadyAction} 等待。
 */
public class SiloAction extends DbAction {

    @Override
    public void init() {
        setId("Silo");
        setDisplayName(msg("action.silo.name"));
    }

    @Override
    public boolean isEnabled() {
        return operation() == Operation.INSTALL && isCluster() && silo() != null;
    }

    @Override
    public void execute(ActionContext ctx) {
        SiloSettings silo = silo();
        if (!silo.runsOn(ctx.node())) {
            ctx.log(msg("action.silo.notHere", ctx.node()));
            return;
        }
        NodeLayout l = layout(ctx);
        if (!ctx.exists(l.silo())) {
            throw new IllegalStateException(msg("action.silo.noBinary", l.silo()));
        }
        if (!ctx.isWindows()) {
            ctx.exec("chmod", "755", l.silo());
        }
        for (String d : silo.dirsOf(ctx.node())) {
            ctx.createDataDirectory(l.nativePath(d));
        }
        ctx.mkdirs(l.siloCerts());
        ctx.mkdirs(l.logDir("silo"));
        ctx.writeText(l.siloLayout(), "# " + msg("silo.layoutHeader") + "\n" + silo.layout());
        new SiloService(l, silo, shared(ctx)).execute(ctx);
        InstanceOps.protectServiceEnv(ctx, l, SiloSettings.SERVICE);
        ctx.log(msg("action.silo.started", silo.endpoint(ctx.node())));
    }

    static final class SiloService extends ServiceAction {
        SiloService(NodeLayout l, SiloSettings silo, SharedSettings shared) {
            setId("SiloService");
            setServiceName(SiloSettings.SERVICE);
            setDescription(Messages.get("service.silo.description"));
            List<String> cmd = new ArrayList<>(List.of(l.silo(), "server", "--address", ":" + silo.port(),
                    "--console-address", ":" + silo.consolePort(), "--certs-dir", l.siloCerts()));
            cmd.addAll(silo.volumes());
            setCommand(cmd.toArray(String[]::new));
            setEnv("MINIO_ROOT_USER", shared.accessKey());
            setEnv("MINIO_ROOT_PASSWORD", shared.secretKey());
            // 多个目录时 silo 缺省拒绝与系统盘在同一文件系统的目录。门槛设为 1 字节就没有磁盘会被当作系统盘
            setEnv("MINIO_ROOTDRIVE_THRESHOLD_SIZE", "1");
            setWorkDir(l.logDir("silo"));
            setAlwaysStart(true);   // 建存储桶和共享存储探针要用
            setWaitForPort(silo.port(), Duration.ofSeconds(60));
        }
    }
}
