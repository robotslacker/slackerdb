package org.slackerdb.installer.internal.journal;

import java.time.Instant;

/**
 * Journal 中的一条记录。
 *
 * @param kind   类别
 * @param target 路径或服务名
 * @param detail 附加信息（如服务托管方式）
 * @param at     时间
 */
public record JournalEntry(Kind kind, String target, String detail, Instant at) {

    public enum Kind {
        /** 本次新建的目录（失败时递归删除，跳过受保护路径）。 */
        CREATED_DIR,
        /** 本次新建的文件。 */
        CREATED_FILE,
        /** 本次注册的服务（失败时注销）。 */
        REGISTERED_SERVICE,
        /** 产品动作登记的自定义撤销（失败时调用）。 */
        CUSTOM_UNDO,
        /** 数据路径：受红线保护，永不删除。 */
        PROTECTED
    }

    public String render() {
        return at + " " + kind + " " + target + (detail == null || detail.isEmpty() ? "" : " " + detail);
    }
}
