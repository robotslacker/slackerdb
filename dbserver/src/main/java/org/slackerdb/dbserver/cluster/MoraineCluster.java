package org.slackerdb.dbserver.cluster;

import ch.qos.logback.classic.Logger;
import org.slackerdb.common.discovery.MulticastAdvertiser;
import org.slackerdb.common.discovery.NetworkAddressUtil;
import org.slackerdb.dbmoraine.cluster.ClusterConfig;
import org.slackerdb.dbmoraine.cluster.ClusterNode;
import org.slackerdb.dbmoraine.cluster.PrimaryInstance;
import org.slackerdb.dbserver.BuildInfo;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;

import java.io.IOException;

/**
 * 把 dbmoraine 的 {@link ClusterNode} 接到 dbserver：节点每个任期新建一个 {@link DBInstance}，
 * 组播通告由节点从启动到停机一直保持。只在 {@link MetadataMode#MORAINE_CLUSTER} 下使用。
 */
public final class MoraineCluster {

    private MoraineCluster() {
    }

    public static ClusterNode node(ServerConfiguration configuration, Logger logger) {
        ClusterConfig config = ClusterConfig.from(MetadataMode.clusterProperties(configuration),
                configuration.isDucklakeEnabled(), configuration.getDucklakeMeta(),
                configuration.getAccess_mode(), System.getenv());
        boolean rest = config.mode() == ClusterConfig.Mode.REST;
        return new ClusterNode(config, configuration.getBindHost(), configuration.getPort(),
                (preAttachSql, writeGate) -> {
                    DBInstance instance = new DBInstance(configuration);
                    instance.setExclusiveMode(true);
                    instance.setClusterPreAttachSql(preAttachSql);
                    instance.setClusterGate(writeGate);
                    instance.setClusterAdvertisedByNode(true);
                    if (rest) {
                        instance.setClusterRestServe(new DBInstance.ClusterRest(
                                restServeHost(configuration), config.restListenPort(), config.restToken()));
                    }
                    return wrap(instance, logger);
                },
                rest ? (preAttachSql, restBaseUrl, restToken) -> {
                    // 成员实例：不设写入闸门，提交经 REST 交给主节点，由 moraine 的 fencing 保证不写错
                    DBInstance instance = new DBInstance(configuration);
                    instance.setExclusiveMode(true);
                    instance.setClusterPreAttachSql(preAttachSql);
                    instance.setClusterAdvertisedByNode(true);
                    instance.setClusterRestMember(new DBInstance.ClusterRest(restBaseUrl, 0, restToken));
                    return wrap(instance, logger);
                } : null,
                () -> advertise(configuration, logger), logger);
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

    /** REST 服务的监听主机：与 PG 端口相同；未指定时监听全部地址。 */
    private static String restServeHost(ServerConfiguration configuration) {
        String host = configuration.getBindHost();
        return host == null || host.isBlank() ? "0.0.0.0" : host;
    }

    /**
     * 节点级组播通告。管理端口不通告（{@code portX = -1}）：StandBy 不提供管理服务，经 dbproxy 的管理请求
     * 不在集群 PoC 范围内。通告失败只记日志：直连与多主机串不依赖它。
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
                    configuration.getInstanceName(), configuration.getPort(), -1)
                    .version(BuildInfo.version()));
            advertiser.start();
            return advertiser::close;
        } catch (IOException | IllegalArgumentException e) {
            logger.error("[CLUSTER] Cannot advertise this node; dbproxy will not find it: {}", e.getMessage());
            return null;
        }
    }
}
