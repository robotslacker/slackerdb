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

        // 执行 SQL（同步）
        app.post("/sql/exec", ctx -> {
            ObjectMapper mapper = new ObjectMapper();
            Map<String, Object> body = mapper.readValue(
                    ctx.body(),
                    new TypeReference<>() {}
            );
            String sid = (String)body.get("sessionId");
            String sql = (String)body.get("sql");

            SqlSession session = sessions.get(sid);
            if (session == null) {
                ctx.status(400).json(Map.of("error", "Invalid session"));
                return;
            }

            // 检查是否已有正在执行的任务（通过 activeFuture）
            if (session.activeFuture != null && !session.activeFuture.isDone()) {
                ctx.status(400).json(Map.of("error", "Another SQL is already running"));
                return;
            }

            // 同步执行 SQL
            try (Statement stmt = session.conn.createStatement()) {
                session.activeStatement = stmt; // 记录激活 stmt，支持 cancel
                session.activeFuture = null; // 同步执行，没有 Future

                boolean hasResult = stmt.execute(sql);

                if (hasResult) {
                    try (ResultSet rs = stmt.getResultSet()) {
                        Map<String, Object> result = resultSetToMap(rs);
                        System.err.println("[SqlReplServer] Result: " + result);
                        ctx.contentType("application/json");
                        ctx.json(result);
                    }
                } else {
                    Map<String, Object> result = Map.of("updateCount", stmt.getUpdateCount());
                    System.err.println("[SqlReplServer] Update count: " + result);
                    ctx.contentType("application/json");
                    ctx.json(result);
                }
            } catch (SQLException e) {
                Map<String, Object> result = Map.of(
                        "error", Objects.toString(e.getMessage(), ""),
                        "sqlState", Objects.toString(e.getSQLState(), "")
                );
                System.err.println("[SqlReplServer] SQL error: " + result);
                ctx.contentType("application/json");
                ctx.json(result);
            } catch (Throwable t) {
                Map<String, Object> result = Map.of(
                        "error", "Internal error: " + Objects.toString(t.getMessage(), ""),
                        "sqlState", "HY000"
                );
                System.err.println("[SqlReplServer] Throwable: " + result);
                ctx.contentType("application/json");
                ctx.json(result);
            } finally {
                session.activeStatement = null; // 执行完成，清空
                session.activeFuture = null;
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

            if (canceled) {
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

    // ---- 工具函数：把 ResultSet 转成 json map ----
    private static Map<String, Object> resultSetToMap(ResultSet rs) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        ResultSetMetaData md = rs.getMetaData();

        int colCount = md.getColumnCount();
        List<String> columns = new ArrayList<>();
        for (int i = 1; i <= colCount; i++) columns.add(md.getColumnLabel(i));

        while (rs.next()) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (String c : columns) {
                row.put(c, rs.getObject(c));
            }
            rows.add(row);
        }

        return Map.of(
                "columns", columns,
                "rows", rows
        );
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
