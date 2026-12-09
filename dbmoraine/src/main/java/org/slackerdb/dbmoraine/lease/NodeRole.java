package org.slackerdb.dbmoraine.lease;

/**
 * 节点角色。状态转换见 docs/CLUSTER-POC-DESIGN.md 的节点状态机。
 *
 * <p>只有一条路通向 {@link #PRIMARY}：赢得新任期（{@link #ATTACHING}），
 * 调用方挂载完成后用 {@link LeaseManager#confirmPrimary(long)} 复读租约确认。
 * 任何异常都进入 {@link #DEMOTING}，由调用方断开 catalog 后再回到 {@link #STANDBY}。
 */
public enum NodeRole {
    /** 转发请求，轮询租约，到期后竞选。 */
    STANDBY,
    /** 已赢得新任期并持续续约，等待调用方挂载 catalog。不得接受写入。 */
    ATTACHING,
    /** 主节点：持续续约，在租约有效期内接受写入。 */
    PRIMARY,
    /** 已失去租约或被封，等待调用方断开 catalog。不得接受写入，也不参与竞选。 */
    DEMOTING
}
