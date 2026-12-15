package org.slackerdb.installer.internal.response;

/** SSH 连接参数：只支持密钥认证（D7）。 */
public class SshSpec {

    private String user;

    private Integer port = 22;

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
