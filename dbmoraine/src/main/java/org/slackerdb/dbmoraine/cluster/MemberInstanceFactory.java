package org.slackerdb.dbmoraine.cluster;

import java.util.List;

/**
 * {@code cluster.mode=rest}：为非主节点新建实例（尚未启动）。实例经 DuckLake REST 挂载主节点提供的 catalog，
 * 在本机执行 SQL。由 dbserver 提供。
 */
@FunctionalInterface
public interface MemberInstanceFactory {

    /**
     * @param preAttachSql 挂载之前、以自动提交执行的语句（加载 moraine、创建 S3 secret，数据文件仍由本机直接读写）；
     *                     含凭据，不得记日志
     * @param restBaseUrl  REST 挂载地址，不含 catalog 路径（本机中转，见 {@link RestRelay}）
     * @param restToken    REST 服务的 token，空串表示不用
     */
    PrimaryInstance create(List<String> preAttachSql, String restBaseUrl, String restToken);
}
