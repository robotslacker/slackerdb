package org.slackerdb.installer.internal.response;

/** 部署模式。YAML 中写作小写：{@code local} / {@code cluster}。 */
public enum Mode {
    /** 本机单机：不走 SSH。 */
    LOCAL,
    /** 多个节点（Linux 或 Windows 10+）：通过 SSH。 */
    CLUSTER
}
