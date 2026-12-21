package org.slackerdb.installer.internal.response;

/** SSH 连接参数：密钥（可带口令）和/或密码；不校验主机指纹（D7）。 */
public class SshSpec {

    private String user;

    private Integer port = 22;

    private String privateKey;

    private String password;

    private String passphrase;

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    /** 私钥口令。 */
    public String getPassphrase() {
        return passphrase;
    }

    public void setPassphrase(String passphrase) {
        this.passphrase = passphrase;
    }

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
