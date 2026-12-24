package org.slackerdb.installer.internal.target;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.response.DeploymentSpec;

/**
 * 按部署段连接节点。引擎和 Web 页面都通过它拿 {@link Target}，测试时替换成 {@code TempDirTarget}。
 */
@FunctionalInterface
public interface TargetConnector {

    /** 本机的节点名：节点列表里写它表示运行安装程序的这台机器，不走 SSH。 */
    String LOCAL = "local";

    Target connect(String node, DeploymentSpec deployment);

    /** 默认实现：{@link #LOCAL} 直接操作本机，其他节点按 {@link DeploymentSpec#sshOf} 连 SSH。 */
    static TargetConnector standard() {
        return (node, deployment) -> {
            if (deployment.isLocal() || LOCAL.equals(node)) {
                return new LocalTarget();
            }
            var ssh = deployment.sshOf(node);
            if (ssh == null) {
                throw new TargetException(I18n.t("target.clusterNeedsSsh"));
            }
            int port = ssh.getPort() == null ? 22 : ssh.getPort();
            return SshTarget.connect(node, port, new SshTarget.Credentials(ssh.getUser(), ssh.getPassword(),
                    ssh.getPrivateKey(), ssh.getPassphrase()));
        };
    }
}
