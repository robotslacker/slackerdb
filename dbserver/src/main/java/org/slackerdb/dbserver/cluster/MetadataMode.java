package org.slackerdb.dbserver.cluster;

import org.slackerdb.dbmoraine.Moraine;
import org.slackerdb.dbmoraine.cluster.ClusterConfig;
import org.slackerdb.dbserver.configuration.ServerConfiguration;

/**
 * 按元数据方式决定节点怎么运行，与节点数无关。
 *
 * <ul>
 *   <li>{@link #MORAINE_CLUSTER}：{@code data_dir=:ducklake:} 且 {@code ducklake_meta=moraine:...}，一个节点也是。
 *       moraine 同一时刻只允许一个写者，选主、StandBy 转发与换主由 dbmoraine 的 {@code ClusterNode} 完成。
 *       {@code access_mode=READ_ONLY} 的节点从不写入，不需要选主：它直接以只读方式挂载 moraine（{@link #DIRECT}），
 *       不参加竞选、不依赖主节点，只是不能写入。</li>
 *   <li>{@link #DIRECT}：其他一切情况。PostgreSQL、quack 等元数据服务支持多个写者，切换与可靠性由元数据服务
 *       自己保证，每个节点都直接运行实例，都可读写；不用 DuckLake 时各节点相互独立。{@code cluster.*} 不起作用。</li>
 * </ul>
 */
public enum MetadataMode {

    MORAINE_CLUSTER,
    DIRECT;

    public static MetadataMode of(ServerConfiguration configuration) {
        return configuration.isDucklakeEnabled() && Moraine.isMoraine(configuration.getDucklakeMeta())
                && !"READ_ONLY".equalsIgnoreCase(configuration.getAccess_mode())
                ? MORAINE_CLUSTER : DIRECT;
    }

    static java.util.Map<String, String> clusterProperties(ServerConfiguration configuration) {
        return configuration.getPluginProperties(ClusterConfig.PREFIX);
    }
}
