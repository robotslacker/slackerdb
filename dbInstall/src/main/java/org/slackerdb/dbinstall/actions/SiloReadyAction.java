package org.slackerdb.dbinstall.actions;

import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.model.NodeLayout;
import org.slackerdb.dbinstall.model.SharedSettings;
import org.slackerdb.dbinstall.model.SiloSettings;
import org.slackerdb.installer.ActionContext;
import org.slackerdb.installer.Host;

import java.util.Map;

/**
 * 等 silo 集群可用，并建立存储桶（已有时跳过）。每个节点都从自己要用的地址检查一次，所以也确认了网络可达。
 * 全部节点的 {@link SiloAction} 完成后才开始。
 */
public class SiloReadyAction extends DbAction {

    static final String RESOURCE = "probe/SiloSetup.java";
    private static final int TIMEOUT_SECONDS = 180;

    @Override
    public void init() {
        setId("SiloReady");
        setDisplayName(msg("action.siloReady.name"));
        setWaitForAllNodes(true);
    }

    @Override
    public boolean isEnabled() {
        return operation() == Operation.INSTALL && isCluster() && silo() != null;
    }

    @Override
    public void execute(ActionContext ctx) {
        NodeLayout l = layout(ctx);
        SharedSettings shared = shared(ctx);
        Host.ExecOutput out = JavaProbe.run(ctx, l, RESOURCE, null,
                Map.of("SILO_USER", shared.accessKey(), "SILO_PASSWORD", shared.secretKey()),
                shared.endpoint(), String.valueOf(TIMEOUT_SECONDS), String.join(",", shared.buckets()));
        if (!out.ok() || !out.stdout().contains("SILO_OK")) {
            throw new IllegalStateException(msg("action.siloReady.failed", ctx.node(), shared.endpoint(),
                    (out.stdout() + "\n" + out.stderr()).trim(), SiloSettings.SERVICE));
        }
        ctx.log(msg("action.siloReady.ok", shared.endpoint(), String.join(", ", shared.buckets())));
    }
}
