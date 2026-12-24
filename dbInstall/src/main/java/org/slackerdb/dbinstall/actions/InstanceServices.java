package org.slackerdb.dbinstall.actions;

import org.slackerdb.dbinstall.model.Instance;
import org.slackerdb.dbinstall.model.NodeLayout;
import org.slackerdb.installer.ServiceAction;

import java.time.Duration;
import java.util.Map;

/**
 * 一个数据库实例的两个服务：{@code slackerdb-<db>-server} 与 {@code slackerdb-<db>-proxy}。
 * 前台运行（conf 里 daemon=false），由 systemd / WinSW 托管；JVM 参数和 S3 凭据通过服务的环境变量传入
 * （systemd 写在 service/&lt;服务名&gt;.env，权限 600，不在 unit 文件里）。
 *
 * <p>实例的个数是动态的（addNodes 一次可能复建多个库），所以这两个服务不是在安装页上静态登记的，
 * 而是在动作执行时创建并直接调用 {@code execute}。</p>
 */
final class InstanceServices {

    static final Duration START_TIMEOUT = Duration.ofSeconds(120);

    private InstanceServices() {
    }

    static final class Server extends ServiceAction {
        Server(Instance i, NodeLayout l, String jar, Map<String, String> env, boolean silo, boolean start) {
            setId("ServerService");
            setServiceName(i.serverService());
            setDescription(msg("service.server.description", i.name()));
            setCommand(l.java(), "$SLACKERDB_JAVA_OPTS", "-Dfile.encoding=UTF-8", "-jar", jar,
                    "--conf", l.serverConf(i.name()), "start");
            setEnv("SLACKERDB_JAVA_OPTS", i.jvmOpts() == null ? "" : i.jvmOpts());
            env.forEach(this::setEnv);
            if (silo) {
                // 重启机器时先启动本节点的 silo
                setAfter(org.slackerdb.dbinstall.model.SiloSettings.SERVICE);
            }
            setStartAfterInstall(start);
            setWaitForPort(i.port(), START_TIMEOUT);
        }
    }

    static final class Proxy extends ServiceAction {
        Proxy(Instance i, NodeLayout l, String jar, boolean start) {
            setId("ProxyService");
            setServiceName(i.proxyService());
            setDescription(msg("service.proxy.description", i.name()));
            setCommand(l.java(), "$DBPROXY_JAVA_OPTS", "-Dfile.encoding=UTF-8", "-jar", jar,
                    "--conf", l.proxyConf(i.name()), "start");
            setEnv("DBPROXY_JAVA_OPTS", i.proxyJvmOpts() == null ? "" : i.proxyJvmOpts());
            setAfter(i.serverService());
            setStartAfterInstall(start);
            setWaitForPort(i.proxyPort(), START_TIMEOUT);
        }
    }
}
