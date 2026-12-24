package org.slackerdb.installer.internal.response;

/** 引擎怎么到达目标机。与产品的部署方式（单机/集群）无关：单机部署到多个节点时也是 {@link #CLUSTER}。 */
public enum Mode {
    /** 只有本机：不走 SSH。 */
    LOCAL,
    /** 按节点列表（Linux 或 Windows 10+）：通过 SSH；其中名为 {@code local} 的是本机。 */
    CLUSTER
}
