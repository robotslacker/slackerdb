package org.slackerdb.installer.demoapp;

import jakarta.validation.Valid;
import org.slackerdb.installer.framework.response.ActionSpec;
import org.slackerdb.installer.framework.response.Doc;
import org.slackerdb.installer.framework.response.Port;
import org.slackerdb.installer.framework.response.Required;
import org.slackerdb.installer.framework.response.Secret;

/** demo 安装动作的响应文件：在框架的公共部分之外加一个 demo 段。 */
public class DemoSpec extends ActionSpec {

    @Valid
    @Required
    @Doc("demo 服务的配置")
    private Demo demo = new Demo();

    public static class Demo {
        @Port
        @Required
        @Doc("服务端口")
        private Integer port = 7000;

        @Required
        @Doc("数据目录（绝对路径；重装、失败回滚都不会删除）")
        private String dataDir;

        @Secret
        @Required
        @Doc("管理员密码")
        private String adminPassword;

        public Integer getPort() {
            return port;
        }

        public void setPort(Integer port) {
            this.port = port;
        }

        public String getDataDir() {
            return dataDir;
        }

        public void setDataDir(String dataDir) {
            this.dataDir = dataDir;
        }

        public String getAdminPassword() {
            return adminPassword;
        }

        public void setAdminPassword(String adminPassword) {
            this.adminPassword = adminPassword;
        }
    }

    public Demo getDemo() {
        return demo;
    }

    public void setDemo(Demo demo) {
        this.demo = demo;
    }
}
