package org.slackerdb.dbmoraine.lease;

import java.util.Objects;

/** 一次条件写的结果。 */
public sealed interface WriteOutcome {

    /** 写入成功，{@code etag} 是新版本的标识。 */
    record Written(String etag) implements WriteOutcome {
        public Written {
            Objects.requireNonNull(etag, "etag");
        }
    }

    /**
     * 条件不满足，确定没有写入：412、If-Match 对象不存在时的 404，
     * 以及 AWS S3 在并发条件写时可能返回的 409。
     */
    record Conflict(String detail) implements WriteOutcome {
    }

    /**
     * 结果未知：超时、连接中断、5xx 等。写入可能已经生效，
     * 调用方必须重读对象、比对 writeId 后才能下结论。
     */
    record Unknown(Throwable cause) implements WriteOutcome {
    }
}
