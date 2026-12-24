package org.slackerdb.installer.internal.engine;

import org.slackerdb.installer.internal.InstallerRuntime;
import org.slackerdb.installer.internal.ProductInfo;
import org.slackerdb.installer.internal.component.ComponentManifest;
import org.slackerdb.installer.internal.payload.PayloadStore;
import org.slackerdb.installer.internal.response.ActionSpec;
import org.slackerdb.installer.internal.response.DeploymentSpec;
import org.slackerdb.installer.internal.response.EnvRefs;
import org.slackerdb.installer.internal.target.Platform;
import org.slackerdb.installer.internal.target.SystemProbe;
import org.slackerdb.installer.internal.target.Target;
import org.slackerdb.installer.internal.target.TargetPaths;

import java.util.List;
import java.util.Map;

/** 检查与步骤共用的节点上下文：当前节点、目标机、响应文件、运行环境。 */
public class NodeContext {

    protected final InstallerRuntime runtime;
    protected final ActionSpec spec;
    protected final Target target;
    protected final NodeLog log;

    public NodeContext(InstallerRuntime runtime, ActionSpec spec, Target target, NodeLog log) {
        this.runtime = runtime;
        this.spec = spec;
        this.target = target;
        this.log = log;
    }

    /** 节点名（本机为 {@code local}）。 */
    public String node() {
        return target.name();
    }

    public Target target() {
        return target;
    }

    public SystemProbe probe() {
        return target.probe();
    }

    public Platform platform() {
        return target.platform();
    }

    public ActionSpec spec() {
        return spec;
    }

    public <S extends ActionSpec> S spec(Class<S> type) {
        return type.cast(spec);
    }

    public DeploymentSpec deployment() {
        return spec.getDeployment();
    }

    public InstallerRuntime runtime() {
        return runtime;
    }

    public ProductInfo product() {
        return runtime.product();
    }

    public PayloadStore payload() {
        return runtime.payload();
    }

    public ComponentManifest componentManifest() {
        return runtime.components();
    }

    /**
     * 本节点要安装的组件：响应文件选择的组件；部署段声明了 {@code roles} 时，按节点角色过滤
     * （见 {@link ComponentManifest#forNode}）。
     */
    public List<String> components() {
        List<String> c = deployment().getComponents();
        if (c == null) {
            return List.of();
        }
        Map<String, List<String>> roles = deployment().getRoles();
        List<String> forNode = roles == null || roles.isEmpty()
                ? c : runtime.components().forNode(c, roles.getOrDefault(node(), List.of()));
        // 混合平台的集群（部署段没有统一平台）：组件按本节点的平台过滤
        if (deployment().getPlatform() != null) {
            return forNode;
        }
        String platform = platform().id();
        return forNode.stream()
                .filter(id -> runtime.components().find(id).map(d -> d.appliesTo(platform)).orElse(true))
                .toList();
    }

    /** 本节点的角色（部署段 {@code roles.<节点>}），没有声明时为空。 */
    public List<String> roles() {
        Map<String, List<String>> roles = deployment().getRoles();
        return roles == null ? List.of() : roles.getOrDefault(node(), List.of());
    }

    public String installDir() {
        return TargetPaths.normalize(deployment().installDirOf(node()));
    }

    /** 安装目录下的路径。 */
    public String installPath(String relative) {
        return TargetPaths.join(installDir(), relative);
    }

    public NodeLog log() {
        return log;
    }

    /** 解析 {@code ${env:NAME}} 引用；不是引用时原样返回。 */
    public String resolve(String value) {
        return EnvRefs.resolve(value, runtime.env());
    }
}
