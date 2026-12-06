package org.slackerdb.installer.framework.response;

/** SSH 连接参数：只支持密钥认证（D7）。 */
public class SshSpec {

    @Required
    @Doc("SSH 用户名；服务也以这个用户运行")
    private String user;

    @Port
    @Doc("SSH 端口")
    private Integer port = 22;

    @Doc("私钥路径（安装器所在机器上）；为空时依次尝试 ~/.ssh/id_ed25519、id_ecdsa、id_rsa")
    private String privateKey;

    public String getUser() {
        return user;
    }

    public void setUser(String user) {
        this.user = user;
    }

    public Integer getPort() {
        return port;
    }

    public void setPort(Integer port) {
        this.port = port;
    }

    public String getPrivateKey() {
        return privateKey;
    }

    public void setPrivateKey(String privateKey) {
        this.privateKey = privateKey;
    }
}
