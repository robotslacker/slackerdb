package org.slackerdb.dbserver.server.repl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import io.javalin.Javalin;
import io.javalin.websocket.WsContext;
import org.duckdb.DuckDBConnection;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.Objects;

public class SqlReplServer {
    private static final Map<String, SqlSession> sessions = new ConcurrentHashMap<>();
    private static final ExecutorService sqlExecutor = Executors.newCachedThreadPool();

    public void run(Javalin app, Connection conn) throws Exception {
        // 创建 session
        app.post("/sql/start", ctx -> {
            String sid = UUID.randomUUID().toString();

            Connection localConn = ((DuckDBConnection)conn).duplicate();
            localConn.setAutoCommit(true);

            SqlSession session = new SqlSession(sid, localConn);
            sessions.put(sid, session);

            ctx.json(Map.of("sessionId", sid));
        });

        // 异步执行 SQL，返回 taskId
        app.post("/sql/exec", ctx -> {
            ObjectMapper mapper = new ObjectMapper();
            Map<String, Object> body = mapper.readValue(
                    ctx.body(),
                    new TypeReference<>() {}
            );
            String sid = (String)body.get("sessionId");
            String sql = (String)body.get("sql");
            Integer fetchSize = (Integer)body.getOrDefault("fetchSize", 100);

            SqlSession session = sessions.get(sid);
            if (session == null) {
                ctx.status(400).json(Map.of("error", "Invalid session"));
                return;
            }

            // 检查是否已有正在执行的任务
            if ("RUNNING".equals(session.taskStatus)) {
                ctx.status(400).json(Map.of("error", "Another SQL is already running"));
                return;
            }

            // 生成 taskId
            String taskId = UUID.randomUUID().toString();
            session.resetTask();
            session.taskId = taskId;
            session.taskStatus = "RUNNING";
            session.activeFuture = null;
            session.activeStatement = null;

            // 提交任务到线程池
            session.activeFuture = sqlExecutor.submit(() -> {
                try {
                    Statement stmt = session.conn.createStatement();
                    if (fetchSize != null && fetchSize > 0) {
                        stmt.setFetchSize(fetchSize);
                    }
                    session.taskStatement = stmt;
                    session.activeStatement = stmt;

                    boolean hasResult = stmt.execute(sql);
                    if (hasResult) {
                        session.taskResultSet = stmt.getResultSet();
                        session.taskStatus = "COMPLETED"; // 结果集就绪
                        session.hasMore = true;
                        // 总行数未知，暂不计算
                    } else {
                        // 更新语句，立即完成
                        session.totalRows = stmt.getUpdateCount();
                        session.taskStatus = "COMPLETED";
                        session.hasMore = false;
                        // 关闭 statement
                        stmt.close();
                        session.taskStatement = null;
                        session.activeStatement = null;
                    }
                } catch (SQLException e) {
                    session.taskStatus = "ERROR";
                    session.error = Objects.toString(e.getMessage(), "");
                    // 清理资源
                    if (session.taskStatement != null) {
                        try { session.taskStatement.close(); } catch (Exception ignored) {}
                        session.taskStatement = null;
                        session.activeStatement = null;
                    }
                    session.taskResultSet = null;
                } catch (Throwable t) {
                    session.taskStatus = "ERROR";
                    session.error = "Internal error: " + Objects.toString(t.getMessage(), "");
                    // 清理资源
                    if (session.taskStatement != null) {
                        try { session.taskStatement.close(); } catch (Exception ignored) {}
                        session.taskStatement = null;
                        session.activeStatement = null;
                    }
                    session.taskResultSet = null;
                }
            });

            // 立即返回 taskId
            ctx.json(Map.of("taskId", taskId, "status", "running"));
        });

        // 获取结果（分页）
        app.post("/sql/fetch", ctx -> {
            ObjectMapper mapper = new ObjectMapper();
            Map<String, Object> body = mapper.readValue(
                    ctx.body(),
                    new TypeReference<>() {}
            );
            String sid = (String)body.get("sessionId");
            String taskId = (String)body.get("taskId");
            Integer maxRows = (Integer)body.getOrDefault("maxRows", 100);

            SqlSession session = sessions.get(sid);
            if (session == null) {
                ctx.status(400).json(Map.of("error", "Invalid session"));
                return;
            }

            if (!taskId.equals(session.taskId)) {
                ctx.status(400).json(Map.of("error", "Invalid taskId"));
                return;
            }

            String status = session.taskStatus;
            if ("RUNNING".equals(status)) {
                // 任务还在执行中，返回 running 状态
                ctx.json(Map.of("status", "running"));
            } else if ("ERROR".equals(status)) {
                ctx.json(Map.of("status", "error", "error", session.error));
            } else if ("COMPLETED".equals(status)) {
                // 检查是否有结果集
                ResultSet rs = session.taskResultSet;
                if (rs == null) {
                    // 更新语句，返回 updateCount
                    ctx.json(Map.of(
                            "status", "completed",
                            "updateCount", session.totalRows
                    ));
                    return;
                }

                // 从结果集读取一批行
                List<Map<String, Object>> rows = new ArrayList<>();
                ResultSetMetaData md = rs.getMetaData();
                int colCount = md.getColumnCount();
                List<String> columns = new ArrayList<>();
                for (int i = 1; i <= colCount; i++) columns.add(md.getColumnLabel(i));

                int fetched = 0;
                boolean more;
                try {
                    while (rs.next() && (maxRows == null || fetched < maxRows)) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (String c : columns) {
                            row.put(c, rs.getObject(c));
                        }
                        rows.add(row);
                        fetched++;
                        session.fetchedRowCount.incrementAndGet();
                    }
                    // 判断是否还有更多行
                    // 可能还有更多行，但我们无法预读而不丢失数据，所以假设还有更多行
                    // fetched < maxRows 意味着结果集耗尽
                    more = maxRows != null && fetched == maxRows;
                } catch (SQLException e) {
                    ctx.json(Map.of("status", "error", "error", e.getMessage()));
                    return;
                }

                session.hasMore = more;

                Map<String, Object> result = new HashMap<>();
                result.put("status", "completed");
                result.put("columns", columns);
                result.put("rows", rows);
                result.put("hasMore", more);
                result.put("fetched", session.fetchedRowCount.get());
                if (!more) {
                    // 没有更多行，关闭结果集和语句
                    try { rs.close(); } catch (Exception ignored) {}
                    try { session.taskStatement.close(); } catch (Exception ignored) {}
                    session.taskResultSet = null;
                    session.taskStatement = null;
                    session.activeStatement = null;
                    session.taskStatus = "IDLE";
                }
                ctx.json(result);
            } else {
                // IDLE 或其他状态
                ctx.json(Map.of("status", "idle"));
            }
        });

        // 取消执行
        app.post("/sql/cancel", ctx -> {
            ObjectMapper mapper = new ObjectMapper();
            Map<String, Object> body = mapper.readValue(
                    ctx.body(),
                    new TypeReference<>() {}
            );
            String sid = (String)body.get("sessionId");
            SqlSession session = sessions.get(sid);
            if (session == null) {
                ctx.status(400).json(Map.of("error", "Invalid session"));
                return;
            }

            boolean canceled = false;
            String message = "";
            Future<?> future = session.activeFuture;
            if (future != null && !future.isDone()) {
                future.cancel(true); // 尝试中断线程
                canceled = true;
                message = "future canceled";
            }

            Statement stmt = session.activeStatement;
            if (stmt != null) {
                try {
                    stmt.cancel();
                    canceled = true;
                    message = "statement canceled";
                } catch (Exception e) {
                    ctx.json(Map.of("error", e.getMessage()));
                    return;
                }
            }

            // 清理任务状态
            if (canceled) {
                session.resetTask();
                ctx.json(Map.of("status", "canceled", "detail", message));
            } else {
                ctx.json(Map.of("status", "no-running-statement"));
            }
        });

        // 关闭 session
        app.post("/sql/close", ctx -> {
            ObjectMapper mapper = new ObjectMapper();
            Map<String, Object> body = mapper.readValue(
                    ctx.body(),
                    new TypeReference<>() {}
            );
            String sid = (String)body.get("sessionId");

            SqlSession session = sessions.remove(sid);
            if (session != null) {
                try {
                    session.conn.close();
                } catch (Exception ignored) {}
            }

            ctx.json(Map.of("status", "closed"));
        });

        // WebSocket：流式 SQL 输出（可选）
        app.ws("/sql/ws", ws -> {
            ws.onConnect(ctx -> {
                // 用户自己先发送 {"sessionId":..., "sql":...}
            });

            ws.onMessage(ctx -> {
                ObjectMapper mapper = new ObjectMapper();
                Map<String, Object> msg = mapper.readValue(
                        ctx.message(),
                        new TypeReference<>() {}
                );
                handleWsSql(ctx, msg);
            });
        });

    }

    // ---- WebSocket SQL 执行（含 cancel）----
    private static void handleWsSql(WsContext ctx, Map<String, Object> msg) {
        String sid = (String)msg.get("sessionId");
        String sql = (String)msg.get("sql");

        SqlSession session = sessions.get(sid);
        if (session == null) {
            ctx.send("{\"error\":\"Invalid session\"}");
            return;
        }

        sqlExecutor.submit(() -> {
            try (Statement stmt = session.conn.createStatement()) {
                session.activeStatement = stmt;

                boolean hasResult = stmt.execute(sql);
                if (hasResult) {
                    try (ResultSet rs = stmt.getResultSet()) {
                        ResultSetMetaData md = rs.getMetaData();
                        int c = md.getColumnCount();
                        while (rs.next()) {
                            Map<String, Object> row = new LinkedHashMap<>();
                            for (int i = 1; i <= c; i++) {
                                row.put(md.getColumnLabel(i), rs.getObject(i));
                            }
                            ctx.send(row.toString()); // 简化实现，可改成 JSON
                        }
                    }
                } else {
                    ctx.send("{\"updateCount\":" + stmt.getUpdateCount() + "}");
                }

                ctx.send("{\"event\":\"done\"}");
            } catch (SQLException e) {
                ctx.send("{\"error\":\"" + e.getMessage() + "\"}");
            } finally {
                session.activeStatement = null;
            }
        });
    }
}
