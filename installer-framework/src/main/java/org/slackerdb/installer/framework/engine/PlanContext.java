package org.slackerdb.installer.framework.engine;

import org.slackerdb.installer.framework.InstallerRuntime;
import org.slackerdb.installer.framework.ProductInfo;
import org.slackerdb.installer.framework.component.ComponentManifest;
import org.slackerdb.installer.framework.config.ParameterCatalog;
import org.slackerdb.installer.framework.payload.PayloadStore;
import org.slackerdb.installer.framework.response.ActionSpec;
import org.slackerdb.installer.framework.response.DeploymentSpec;
import org.slackerdb.installer.framework.target.TargetPaths;

import java.util.List;
import java.util.Map;

/** 生成计划时的上下文（尚未连接节点）。 */
public final class PlanContext {

    private final InstallerRuntime runtime;
    private final ActionSpec spec;

    public PlanContext(InstallerRuntime runtime, ActionSpec spec) {
        this.runtime = runtime;
        this.spec = spec;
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
        return TargetPaths.normalize(deployment().getInstallDir());
    }

    public String installPath(String relative) {
        return TargetPaths.join(installDir(), relative);
    }

    public ComponentManifest components() {
        return runtime.components();
    }

    public ParameterCatalog parameters() {
        return runtime.parameters();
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
