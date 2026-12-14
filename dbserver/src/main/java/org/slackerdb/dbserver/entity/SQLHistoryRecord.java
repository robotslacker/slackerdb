package org.slackerdb.dbserver.entity;

import java.time.LocalDateTime;

public record SQLHistoryRecord (
        String type,
        long   ID,
        long   ServerID,
        int    SessionId,
        String ClientIP,
        String SQL,
        long   SqlId,
        LocalDateTime StartTime,
        LocalDateTime EndTime,
        int     SQLCode,
        long    AffectedRows,
        String  ErrorMsg,
        SqlStats Stats
)
{
    /** 不带执行统计的记录（INSERT，或没有开启 / 拿不到统计的 UPDATE）。 */
    public SQLHistoryRecord(String type, long ID, long ServerID, int SessionId, String ClientIP, String SQL, long SqlId,
                            LocalDateTime StartTime, LocalDateTime EndTime, int SQLCode, long AffectedRows, String ErrorMsg)
    {
        this(type, ID, ServerID, SessionId, ClientIP, SQL, SqlId, StartTime, EndTime, SQLCode, AffectedRows, ErrorMsg, null);
    }
}
