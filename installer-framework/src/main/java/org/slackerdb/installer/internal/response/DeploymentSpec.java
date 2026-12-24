package org.slackerdb.installer.internal.response;

import org.slackerdb.installer.internal.target.TargetConnector;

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

    private Mode mode;

    private String platform;

    private String installDir;

    private List<String> components = new ArrayList<>();

    private SshSpec ssh;

    /** 节点自己的 SSH 登录、程序目录；没有的节点用 {@link #ssh}、{@link #installDir}。 */
    private final Map<String, SshSpec> nodeSsh = new LinkedHashMap<>();

    private final Map<String, String> nodeDirs = new LinkedHashMap<>();

    private List<String> nodes = new ArrayList<>();

    private Map<String, List<String>> roles = new LinkedHashMap<>();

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

    public SshSpec sshOf(String node) {
        return nodeSsh.getOrDefault(node, ssh);
    }

    public String installDirOf(String node) {
        return nodeDirs.getOrDefault(node, installDir);
    }

    /** 全部 SSH 登录设置（用来隐藏日志里的口令）。 */
    public List<SshSpec> allSsh() {
        List<SshSpec> out = new ArrayList<>(nodeSsh.values());
        if (ssh != null) {
            out.add(ssh);
        }
        return out;
    }

    public void setNode(String node, SshSpec login, String dir) {
        if (login != null) {
            nodeSsh.put(node, login);
        }
        if (dir != null) {
            nodeDirs.put(node, dir);
        }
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
