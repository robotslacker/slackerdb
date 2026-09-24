package org.slackerdb.dbserver.entity;

import java.sql.PreparedStatement;
import java.sql.ResultSet;

public class ParsedStatement {
    public String sql;
    /**
     * 客户端发来的语句原文（未经 SQLReplacer 改写）。
     *
     * <p>审计需要它：{@code SET}/{@code SHOW} 这类语句会被改写成空串，
     * 只留改写后的 {@link #sql} 会让历史表里出现一条"空语句"，看不出客户端到底发了什么。</p>
     */
    public String originalSql;
    public boolean isPlSql = false;
    public PreparedStatement preparedStatement;
    public ResultSet resultSet;
    public int[] parameterDataTypeIds;
    public long nRowsAffected = 0;
}
