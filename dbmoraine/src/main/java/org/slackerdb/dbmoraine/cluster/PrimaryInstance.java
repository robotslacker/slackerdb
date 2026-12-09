package org.slackerdb.dbmoraine.cluster;

/**
 * 节点赢得任期后运行的数据库实例（dbserver 的 {@code DBInstance}）。
 *
 * <p>dbmoraine 不依赖 dbserver，节点只通过这个接口启动和关闭实例；实现由 dbserver 提供，见
 * {@link PrimaryInstanceFactory}。</p>
 */
public interface PrimaryInstance {

    /** 启动实例并挂载 catalog，挂载完成才返回。失败时抛出 {@link RuntimeException}。 */
    void start();

    /**
     * 因失去任期而关闭实例：跳过检查点等一切可能写 catalog 的收尾动作。
     * 可能卡住，节点负责超时（超时即结束进程）。
     */
    void stopForDemotion();
}
