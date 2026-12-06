package org.slackerdb.installer.framework.check;

import org.slackerdb.installer.framework.target.Target;

import java.util.List;
import java.util.Map;

/**
 * 跨节点的检查（如时钟偏差、共享存储跨节点可见性），在所有节点连接后执行一次。
 */
public interface ClusterCheck {

    String id();

    default String description() {
        return id();
    }

    default Phase phase() {
        return Phase.PRE;
    }

    Severity severity();

    /** 只有一个节点时是否跳过。 */
    default boolean needsMultipleNodes() {
        return true;
    }

    /**
     * @param targets 节点名 → 已连接的目标机
     * @return 每个有结论的节点一条（节点名可以是 {@code *} 表示整体）
     */
    List<Map.Entry<String, CheckResult>> run(Map<String, Target> targets);
}
