package org.slackerdb.dbmoraine.cluster;

/**
 * 从 SQL 错误中识别出的集群事件，交给 {@link ClusterNode}。
 *
 * <p>静态挂钩：错误统一经过 {@code SqlStateMapper}，而那里拿不到节点对象。
 * 集群模式下一个进程只运行一个节点，因此一个全局监听器就够了；非集群模式下为空，不做任何事。</p>
 */
public final class ClusterSignals {

    private static volatile Runnable fencedListener;

    private ClusterSignals() {
    }

    /** 由 {@link ClusterNode} 设置；测试也用它。 */
    public static void onFenced(Runnable listener) {
        fencedListener = listener;
    }

    /** 某次读写报了 moraine 的 {@code writer fenced}：本节点已不是写者。 */
    public static void fenced() {
        Runnable l = fencedListener;
        if (l != null) {
            l.run();
        }
    }
}
