package org.slackerdb.dbserver.cluster;

import org.slackerdb.dbmoraine.Moraine;
import org.slackerdb.dbmoraine.cluster.ClusterConfig;
import org.slackerdb.dbserver.configuration.ServerConfiguration;

import java.util.List;

/**
 * 按元数据方式决定节点怎么运行。
 *
 * <ul>
 *   <li>{@link #MORAINE_CLUSTER}：{@code data_dir=:ducklake:}、{@code ducklake_meta=moraine:...} 且配置了
 *       {@code cluster.name}。moraine 同一时刻只允许一个写者，选主、StandBy 转发与换主由 dbmoraine 的
 *       {@code ClusterNode} 完成。</li>
 *   <li>{@link #DIRECT}：其他一切情况，包括 PostgreSQL、quack 等元数据服务。元数据的切换与可靠性由元数据服务
 *       自己保证，dbserver 不选主、不转发、不做任何切换：每个节点都直接运行实例，都可读写。
 *       这时配置的 {@code cluster.*} 不起作用，启动时记一条警告。单节点使用 moraine（不配 {@code cluster.name}）
 *       也属于这一种。</li>
 * </ul>
 */
public enum MetadataMode {

    MORAINE_CLUSTER,
    DIRECT;

    public static MetadataMode of(ServerConfiguration configuration) {
        return ClusterConfig.isConfigured(clusterProperties(configuration)) && isMoraine(configuration)
                ? MORAINE_CLUSTER : DIRECT;
    }

    /** 启动时要记录的警告：配了 {@code cluster.*} 却不会用到。 */
    public static List<String> warnings(ServerConfiguration configuration) {
        if (of(configuration) == DIRECT && !clusterProperties(configuration).isEmpty()) {
            return List.of("cluster.* is ignored: the metadata catalog is not moraine, so it keeps itself available"
                    + " and every node reads and writes directly, without election or forwarding");
        }
        return List.of();
    }

    static java.util.Map<String, String> clusterProperties(ServerConfiguration configuration) {
        return configuration.getPluginProperties(ClusterConfig.PREFIX);
    }

    private static boolean isMoraine(ServerConfiguration configuration) {
        return configuration.isDucklakeEnabled() && Moraine.isMoraine(configuration.getDucklakeMeta());
    }
}
