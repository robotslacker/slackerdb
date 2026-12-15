package org.slackerdb.example.hello;

import org.slackerdb.installer.ServiceAction;

/**
 * 注册系统服务（Linux：systemd；Windows：WinSW）并启动。
 * 没有 root/管理员权限时，框架把注册命令写进 root 脚本，安装结束时提示用户执行。
 */
public class HelloService extends ServiceAction {

    @Override
    public void init() {
        setServiceName("hello-server");
        setDescription(msg("hello.service.description"));
        if (isWindows()) {
            setCommand("${installDir}\\bin\\hello-server.cmd", "${installDir}\\conf\\hello.conf");
        } else {
            setCommand("${installDir}/bin/hello-server", "${installDir}/conf/hello.conf");
        }
    }
}
