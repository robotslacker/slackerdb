package org.slackerdb.dbmoraine.lease;

import java.util.Objects;

/**
 * 读到的一个租约版本及其 ETag。ETag 只做不透明的比较，不解析其内容。
 *
 * @param record 租约内容
 * @param etag   存储返回的版本标识，用作下一次条件写的 If-Match
 */
public record VersionedLease(LeaseRecord record, String etag) {
    public VersionedLease {
        Objects.requireNonNull(record, "record");
        Objects.requireNonNull(etag, "etag");
    }
}
