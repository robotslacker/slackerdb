package org.slackerdb.dbsyncer.model;

import java.util.Objects;

/**
 * 统一位点：PG 的 commit LSN，或 MySQL 的 (binlog file, next position) + GTID 集合。
 *
 * <p>MySQL 源库开了 GTID 时，{@link #gtidSet} 是"已应用到这里为止"的全部事务（与
 * {@code @@gtid_executed} 同一种格式），续传按它定位，源库切换（主从切换、换实例）后仍然接得上；
 * file/position 只对同一台源库有意义，保留用于展示、lag 计算和未开 GTID 的源库。
 * {@link #serverUuid} 记录产生这个 file/position 的源库，用来发现"换了源库但仍按 file/position 续传"。</p>
 */
public final class TxPosition {

    public enum Kind {
        PG_LSN, MYSQL_BINLOG
    }

    public final Kind kind;
    public final long lsn;
    public final String binlogFile;
    public final long binlogPosition;
    /** MySQL：已应用的 GTID 集合；源库未开 GTID（或旧检查点）时为 null。 */
    public final String gtidSet;
    /** MySQL：file/position 所属源库的 {@code @@server_uuid}；旧检查点为 null。 */
    public final String serverUuid;

    private TxPosition(Kind kind, long lsn, String binlogFile, long binlogPosition, String gtidSet,
                       String serverUuid) {
        this.kind = kind;
        this.lsn = lsn;
        this.binlogFile = binlogFile;
        this.binlogPosition = binlogPosition;
        this.gtidSet = gtidSet == null || gtidSet.isBlank() ? null : gtidSet;
        this.serverUuid = serverUuid == null || serverUuid.isBlank() ? null : serverUuid;
    }

    public static TxPosition pg(long lsn) {
        return new TxPosition(Kind.PG_LSN, lsn, null, 0, null, null);
    }

    public static TxPosition mysql(String file, long position) {
        return new TxPosition(Kind.MYSQL_BINLOG, 0, file, position, null, null);
    }

    public static TxPosition mysql(String file, long position, String gtidSet, String serverUuid) {
        return new TxPosition(Kind.MYSQL_BINLOG, 0, file, position, gtidSet, serverUuid);
    }

    /** 同一位点，去掉 GTID（源库关闭 GTID 后按 file/position 续传）。 */
    public TxPosition withoutGtid() {
        return new TxPosition(kind, lsn, binlogFile, binlogPosition, null, serverUuid);
    }

    public boolean isPg() {
        return kind == Kind.PG_LSN;
    }

    public String typeName() {
        return kind == Kind.PG_LSN ? "pg_lsn" : "mysql_binlog";
    }

    public String display() {
        if (kind == Kind.PG_LSN) {
            return String.format("%X/%X", (lsn >>> 32) & 0xFFFFFFFFL, lsn & 0xFFFFFFFFL);
        }
        return binlogFile + ":" + binlogPosition;
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof TxPosition that)) {
            return false;
        }
        return kind == that.kind && lsn == that.lsn && binlogPosition == that.binlogPosition
                && Objects.equals(binlogFile, that.binlogFile) && Objects.equals(gtidSet, that.gtidSet)
                && Objects.equals(serverUuid, that.serverUuid);
    }

    @Override
    public int hashCode() {
        return Objects.hash(kind, lsn, binlogFile, binlogPosition, gtidSet, serverUuid);
    }

    @Override
    public String toString() {
        return display();
    }
}
