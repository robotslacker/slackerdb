package org.slackerdb.installer.framework.response;

import jakarta.validation.Valid;
import org.slackerdb.installer.framework.target.TargetConnector;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 通用部署段：描述“装在哪里”。所有动作的响应文件都带这一段（{@link ActionSpec#getDeployment()}）。
 *
 * <p>集群模式下 {@code ssh} 与 {@code nodes} 必填，这条跨字段规则由框架在
 * {@link SpecValidator} 中统一检查。</p>
 */
public class DeploymentSpec {

    @Required
    @Doc("部署模式：local（本机）或 cluster（通过 SSH 安装到多个 Linux 节点）")
    private Mode mode;

    @Required
    @Doc("目标平台，如 linux-x64；所有节点必须是这个平台")
    private String platform;

    @Required
    @Doc("安装目录（目标机上的绝对路径）")
    private String installDir;

    @Doc("要安装的组件 id 列表，见组件清单（产品没有组件清单时可省略）")
    private List<String> components = new ArrayList<>();

    @Valid
    @Doc("SSH 连接参数（仅 cluster 模式）")
    private SshSpec ssh;

    @Doc("节点主机名或 IP（仅 cluster 模式）")
    private List<String> nodes = new ArrayList<>();

    @Doc("节点角色（可选）：<节点>: [角色...]")
    private Map<String, List<String>> roles = new LinkedHashMap<>();

    @Valid
    private OptionsSpec options = new OptionsSpec();

    public boolean isLocal() {
        return mode == Mode.LOCAL;
    }

    public boolean isCluster() {
        return mode == Mode.CLUSTER;
    }

    /** 本次要操作的节点：本机模式为 {@code [local]}。 */
    public List<String> targetNodes() {
        if (isLocal()) {
            return List.of(TargetConnector.LOCAL);
        }
        return nodes == null ? List.of() : List.copyOf(nodes);
    }

    public int parallelism() {
        return options == null || options.getParallelism() == null ? 4 : options.getParallelism();
    }

    public Mode getMode() {
        return mode;
    }

    public void setMode(Mode mode) {
        this.mode = mode;
    }

    public String getPlatform() {
        return platform;
    }

    public void setPlatform(String platform) {
        this.platform = platform;
    }

    public String getInstallDir() {
        return installDir;
    }

    public void setInstallDir(String installDir) {
        this.installDir = installDir;
    }

    public List<String> getComponents() {
        return components;
    }

    public void setComponents(List<String> components) {
        this.components = components == null ? new ArrayList<>() : components;
    }

    public SshSpec getSsh() {
        return ssh;
    }

    public void setSsh(SshSpec ssh) {
        this.ssh = ssh;
    }

    public List<String> getNodes() {
        return nodes;
    }

    public void setNodes(List<String> nodes) {
        this.nodes = nodes == null ? new ArrayList<>() : nodes;
    }

    public Map<String, List<String>> getRoles() {
        return roles;
    }

    public void setRoles(Map<String, List<String>> roles) {
        this.roles = roles == null ? new LinkedHashMap<>() : roles;
    }

    public OptionsSpec getOptions() {
        return options;
    }

    public void setOptions(OptionsSpec options) {
        this.options = options;
    }
}
