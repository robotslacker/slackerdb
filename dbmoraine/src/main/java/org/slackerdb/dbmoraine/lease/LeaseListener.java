package org.slackerdb.dbmoraine.lease;

/**
 * 角色变化通知。回调在租约线程或调用 {@link LeaseManager} 的线程上执行，必须很快返回：
 * 挂载、断开 catalog 等耗时操作应交给其他线程，完成后再调用
 * {@link LeaseManager#confirmPrimary(long)} 或 {@link LeaseManager#demotionComplete(boolean)}。
 */
public interface LeaseListener {

    /** 赢得任期 {@code term}：调用方应以读写方式挂载 catalog，完成后调用 confirmPrimary。 */
    default void onAcquired(long term) {
    }

    /**
     * 失去任期 {@code term}：调用方必须立即停止接受写入、断开 catalog，
     * 完成后调用 demotionComplete。不得自动重新挂载。
     */
    default void onLost(long term, String reason) {
    }
}
