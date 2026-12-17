package org.slackerdb.dbserver.cluster;

import ch.qos.logback.classic.Logger;
import org.slackerdb.common.discovery.MulticastAdvertiser;
import org.slackerdb.common.discovery.NetworkAddressUtil;
import org.slackerdb.dbmoraine.cluster.ClusterConfig;
import org.slackerdb.dbmoraine.cluster.ClusterNode;
import org.slackerdb.dbmoraine.cluster.PrimaryInstance;
import org.slackerdb.dbmoraine.lease.LeaderInfo;
import org.slackerdb.dbserver.BuildInfo;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;

import org.slackerdb.common.exceptions.ServerException;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 把 dbmoraine 的 {@link ClusterNode} 接到 dbserver：节点每个任期新建一个 {@link DBInstance}，
 * 组播通告由节点从启动到停机一直保持。只在 {@link MetadataMode#MORAINE_CLUSTER} 下使用。
 */
public final class MoraineCluster {

    private MoraineCluster() {
    }

    public static ClusterNode node(ServerConfiguration configuration, Logger logger) {
        ClusterConfig.Local local = new ClusterConfig.Local(configuration.getData(), nodeHost(configuration),
                configuration.getPort(), moraineExtension(configuration.getExtension_dir()));
        ClusterConfig config = ClusterConfig.from(MetadataMode.clusterProperties(configuration), local,
                configuration.isDucklakeEnabled(), configuration.getDucklakeMeta(),
                configuration.getDucklakePath(), configuration.getAccess_mode(), System.getenv());
        AtomicReference<ClusterNode> node = new AtomicReference<>();
        DBInstance.ClusterNodeView view = new DBInstance.ClusterNodeView() {
            @Override
            public String nodeId() {
                return config.nodeId();
            }

            @Override
            public Optional<LeaderInfo> primary() {
                ClusterNode current = node.get();
                return current == null ? Optional.empty() : current.leader();
            }
        };
        node.set(new ClusterNode(config, configuration.getBindHost(), configuration.getPort(),
                (preAttachSql, writeGate) -> {
                    DBInstance instance = new DBInstance(configuration);
                    instance.setExclusiveMode(true);
                    instance.setClusterPreAttachSql(preAttachSql);
                    instance.setClusterGate(writeGate);
                    instance.setClusterAdvertisedByNode(true);
                    instance.setClusterRestServe(new DBInstance.ClusterRest(
                            restServeHost(configuration), config.restPort(), config.restToken()));
                    instance.setClusterNodeView(view);
                    return wrap(instance, logger);
                },
                (preAttachSql, restBaseUrl, restToken) -> {
                    // 成员实例：不设写入闸门，提交经 REST 交给主节点，由 moraine 的 fencing 保证不写错
                    DBInstance instance = new DBInstance(configuration);
                    instance.setExclusiveMode(true);
                    instance.setClusterPreAttachSql(preAttachSql);
                    instance.setClusterAdvertisedByNode(true);
                    instance.setClusterRestMember(new DBInstance.ClusterRest(restBaseUrl, 0, restToken));
                    instance.setClusterNodeView(view);
                    return wrap(instance, logger);
                },
                () -> advertise(configuration, logger), logger));
        return node.get();
    }

    private static PrimaryInstance wrap(DBInstance instance, Logger logger) {
        return new PrimaryInstance() {
            @Override
            public void start() {
                instance.start(logger);
            }

            @Override
            public void start(Runnable beforeListen) {
                instance.setBeforeListen(beforeListen);
                instance.start(logger);
            }

            @Override
            public void stopForDemotion() {
                instance.stopForDemotion();
            }

            @Override
            public boolean restartRestService() {
                return instance.restartClusterRestServe();
            }
        };
    }

    /**
     * 其他节点与客户端访问本节点的地址：与组播通告选的相同（{@code advertise_nic}，否则具体的 {@code bind}，
     * 否则自动选一块网卡）。节点地址与 REST 地址都用它，写进租约。
     */
    static String nodeHost(ServerConfiguration configuration) {
        try {
            return NetworkAddressUtil.resolveForAdvertise(configuration.getAdvertiseNic(), configuration.getBindHost())
                    .getAddress().getHostAddress();
        } catch (IOException | IllegalArgumentException e) {
            throw new ServerException("cluster mode cannot tell this node's address: " + e.getMessage()
                    + "; set advertise_nic or bind to the address the other nodes reach this node at");
        }
    }

    /**
     * {@code extension_dir} 下已有的 moraine 扩展文件。只查找，不安装：DuckDB 按
     * {@code <extension_dir>/<DuckDB 版本>/<平台>/} 列出已安装的扩展；{@code extension_dir} 为空时是 DuckDB 的默认目录。
     */
    public static String moraineExtension(String extensionDir) {
        try (Connection c = DriverManager.getConnection("jdbc:duckdb:");
             Statement st = c.createStatement()) {
            if (extensionDir != null && !extensionDir.isBlank()) {
                st.execute("SET extension_directory = '" + extensionDir.replace("'", "''") + "'");
            }
            try (ResultSet rs = st.executeQuery("SELECT install_path FROM duckdb_extensions()"
                    + " WHERE extension_name = 'moraine' AND installed")) {
                if (rs.next() && rs.getString(1) != null && !rs.getString(1).isBlank()) {
                    return rs.getString(1);
                }
            }
            String where;
            try (ResultSet rs = st.executeQuery("SELECT current_setting('extension_directory'), version(),"
                    + " (SELECT platform FROM pragma_platform())")) {
                rs.next();
                String dir = rs.getString(1);
                where = (dir == null || dir.isBlank() ? "~/.duckdb/extensions" : dir)
                        + "/" + rs.getString(2) + "/" + rs.getString(3) + "/";
            }
            throw new ServerException("cluster mode needs the moraine extension, but " + where
                    + "moraine.duckdb_extension does not exist; copy it there (it is not installed automatically)");
        } catch (SQLException e) {
            throw new ServerException("cannot look for the moraine extension: " + e.getMessage());
        }
    }

    /** REST 服务的监听主机：与 PG 端口相同；未指定时监听全部地址。 */
    private static String restServeHost(ServerConfiguration configuration) {
        String host = configuration.getBindHost();
        return host == null || host.isBlank() ? "0.0.0.0" : host;
    }

    /**
     * 节点级组播通告，与单节点一样带上 PG 端口和管理端口（{@code port_x}）：主节点与成员都运行完整的实例，
     * 管理端口都可用。通告失败只记日志：直连与多主机串不依赖它。
     */
    private static AutoCloseable advertise(ServerConfiguration configuration, Logger logger) {
        if (!configuration.isAdvertiseEnabled()) {
            return null;
        }
        try {
            NetworkAddressUtil.Candidate candidate = NetworkAddressUtil.resolveForAdvertise(
                    configuration.getAdvertiseNic(), configuration.getBindHost());
            configuration.setAdvertiseHost(candidate.getAddress().getHostAddress());
            MulticastAdvertiser advertiser = new MulticastAdvertiser(logger, new MulticastAdvertiser.Options(
                    configuration.getAdvertiseAddress(), candidate.getNic(), candidate.getAddress(),
                    configuration.getInstanceName(), configuration.getPort(), configuration.getPortX())
                    .version(BuildInfo.version()));
            advertiser.start();
            return advertiser::close;
        } catch (IOException | IllegalArgumentException e) {
            logger.error("[CLUSTER] Cannot advertise this node; dbproxy will not find it: {}", e.getMessage());
            return null;
        }
    }
}
