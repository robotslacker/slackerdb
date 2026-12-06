package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import java.util.ArrayList;
import java.util.List;

/**
 * 节点页（仅集群模式显示）：节点列表与 SSH 参数。下一步前框架会连接全部节点：
 * 任一节点连不上、不是 Linux、或平台不一致都会报错；然后对每个节点调用 {@link #checkNode(Host)}。
 *
 * <p>只支持 SSH 密钥登录，不支持密码，不校验主机指纹。变量：{@code install.nodes}、{@code install.ssh.user}、
 * {@code install.ssh.port}、{@code install.ssh.keyFile}；节点角色写在响应文件 {@code install.roles.<节点>: [角色]}。</p>
 */
public class NodesPage extends InstallerPage {

    public static final String NODES = "install.nodes";
    public static final String SSH_USER = "install.ssh.user";
    public static final String SSH_PORT = "install.ssh.port";
    public static final String SSH_KEY = "install.ssh.keyFile";

    public NodesPage() {
        setMessage(I18n.t("page.nodes.message"));
        addListField(NODES, I18n.t("page.nodes.nodes"));
        addTextField(SSH_USER, I18n.t("page.nodes.sshUser")).defaultValue(System.getProperty("user.name"))
                .help(I18n.t("page.nodes.sshUserHelp"));
        addPortField(SSH_PORT, I18n.t("page.nodes.sshPort")).defaultValue(22);
        addFileField(SSH_KEY, I18n.t("page.nodes.keyFile")).optional()
                .help(I18n.t("page.nodes.keyFileHelp"));
    }

    @Override
    protected String defaultTitle() {
        return I18n.t("page.nodes.title");
    }

    @Override
    public boolean isVisible() {
        return isCluster();
    }

    /** 对每个已连接节点的额外检查（如操作系统版本）。默认通过。 */
    public Result checkNode(Host host) {
        return Result.ok();
    }

    @Override
    public List<Result> frameworkChecks() {
        List<String> nodes = getList(NODES);
        if (nodes.size() != nodes.stream().distinct().count()) {
            return List.of(Result.error(NODES, I18n.t("page.nodes.duplicate")));
        }
        List<Host> hosts;
        try {
            hosts = hosts();
        } catch (RuntimeException e) {
            return List.of(Result.error(NODES, e.getMessage()));
        }
        List<Result> out = new ArrayList<>();
        String first = hosts.getFirst().platform();
        for (Host h : hosts) {
            if (!h.isLinux()) {
                out.add(Result.error(I18n.t("page.nodes.notLinux", h.name(), h.platform())));
            } else if (!h.platform().equals(first)) {
                out.add(Result.error(I18n.t("page.nodes.mixedPlatform", h.name(), h.platform(), hosts.getFirst().name(), first)));
            }
        }
        if (out.isEmpty()) {
            Result r = onEachHost(this::checkNode);
            if (!r.isOk()) {
                out.add(r);
            }
        }
        return out;
    }
}
