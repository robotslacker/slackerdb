package org.slackerdb.installer.internal.engine;

import org.slackerdb.installer.internal.InstallerRuntime;
import org.slackerdb.installer.internal.ProductInfo;
import org.slackerdb.installer.internal.component.ComponentManifest;
import org.slackerdb.installer.internal.payload.PayloadStore;
import org.slackerdb.installer.internal.response.ActionSpec;
import org.slackerdb.installer.internal.response.DeploymentSpec;
import org.slackerdb.installer.internal.target.TargetPaths;

import java.util.List;
import java.util.Map;

/** 生成计划时的上下文（尚未连接节点）。 */
public final class PlanContext {

    private final InstallerRuntime runtime;
    private final ActionSpec spec;
    private final String node;

    public PlanContext(InstallerRuntime runtime, ActionSpec spec) {
        this(runtime, spec, null);
    }

    private PlanContext(InstallerRuntime runtime, ActionSpec spec, String node) {
        this.runtime = runtime;
        this.spec = spec;
        this.node = node;
    }

    /** 说明某个节点上的步骤时用：程序目录是这个节点的。 */
    PlanContext forNode(String n) {
        return new PlanContext(runtime, spec, n);
    }

    public InstallerRuntime runtime() {
        return runtime;
    }

    public ProductInfo product() {
        return runtime.product();
    }

    public ActionSpec spec() {
        return spec;
    }

    public DeploymentSpec deployment() {
        return spec.getDeployment();
    }

    public String installDir() {
        return TargetPaths.normalize(deployment().installDirOf(node));
    }

    public String installPath(String relative) {
        return TargetPaths.join(installDir(), relative);
    }

    public ComponentManifest components() {
        return runtime.components();
    }

    public PayloadStore payload() {
        return runtime.payload();
    }

    /** 所选组件解压后的总字节数（没有安装包时为 0）。 */
    public long payloadSize() {
        String platform = deployment().getPlatform();
        if (platform == null) {
            return 0;
        }
        Map<String, Long> sizes = runtime.payload().fileSizes(platform);
        List<String> selected = deployment().getComponents() == null ? List.of() : deployment().getComponents();
        if (runtime.components().isEmpty()) {
            return sizes.values().stream().mapToLong(Long::longValue).sum();
        }
        return runtime.components().sizeOf(selected, sizes);
    }
}
