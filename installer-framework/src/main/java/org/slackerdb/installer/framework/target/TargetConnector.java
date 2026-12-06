package org.slackerdb.installer.framework.target;

import org.slackerdb.installer.framework.response.DeploymentSpec;

/**
 * 按部署段连接节点。引擎和 Web 页面都通过它拿 {@link Target}，测试时替换成 {@code TempDirTarget}。
 */
@FunctionalInterface
public interface TargetConnector {

    /** 本机部署时节点名固定为这个值。 */
    String LOCAL = "local";

    Target connect(String node, DeploymentSpec deployment);

    /** 默认实现：local 模式连本机，cluster 模式按 deployment.ssh 连 SSH。 */
    static TargetConnector standard() {
        return (node, deployment) -> {
            if (deployment.isLocal()) {
                return new LocalTarget();
            }
            var ssh = deployment.getSsh();
            if (ssh == null) {
                throw new TargetException("集群模式需要 deployment.ssh");
            }
            int port = ssh.getPort() == null ? 22 : ssh.getPort();
            return SshTarget.connect(node, port, ssh.getUser(), ssh.getPrivateKey());
        };
    }
}
