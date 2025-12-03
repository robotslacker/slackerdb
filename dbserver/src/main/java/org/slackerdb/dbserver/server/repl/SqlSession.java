package org.slackerdb.dbserver.server.repl;

import java.sql.Connection;
import java.sql.Statement;
import java.util.concurrent.Future;

public class SqlSession {
    public final String id;
    public final Connection conn;
    public volatile Statement activeStatement;  // 用于 cancel()
    public volatile Future<?> activeFuture;    // 用于取消任务

    public SqlSession(String id, Connection conn) {
        this.id = id;
        this.conn = conn;
    }
}

