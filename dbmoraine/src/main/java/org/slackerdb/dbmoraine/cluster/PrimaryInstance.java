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
     * 同 {@link #start()}，但在挂载完成、即将监听 PG 端口之前先执行 {@code beforeListen}。
     * 节点用它在最后一刻才关闭占着同一端口的 StandBy 监听，端口不可用的时间只剩绑定端口本身。
     * 挂载失败时 {@code beforeListen} 不会执行。
     */
    default void start(Runnable beforeListen) {
        beforeListen.run();
        start();
    }

    /**
     * 因失去任期而关闭实例：跳过检查点等一切可能写 catalog 的收尾动作。
     * 可能卡住，节点负责超时（超时即结束进程）。
     */
    void stopForDemotion();

    /**
     * {@code cluster.mode=rest} 的主节点：重新启动本实例的 REST 服务（服务被停掉或线程异常退出时）。
     *
     * @return 重启成功返回 true；不提供 REST 服务或重启失败返回 false
     */
    default boolean restartRestService() {
        return false;
    }
}
