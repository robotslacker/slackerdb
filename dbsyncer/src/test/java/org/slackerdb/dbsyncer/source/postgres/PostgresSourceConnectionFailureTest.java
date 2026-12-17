package org.slackerdb.dbsyncer.source.postgres;

import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;

import java.io.EOFException;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 哪些错误按断线重连（第 3 节问题 9）：按 SQLSTATE 判断，不依赖消息文本。 */
class PostgresSourceConnectionFailureTest {

    @Test
    void restartWindowErrorsAreReconnectable() {
        // 重启窗口里重连：消息里没有 connection/socket，旧逻辑当成致命错误
        assertTrue(PostgresSource.isConnectionFailure(
                new SQLException("FATAL: the database system is starting up", "57P03")));
        assertTrue(PostgresSource.isConnectionFailure(
                new SQLException("FATAL: the database system is shutting down", "57P03")));
        assertTrue(PostgresSource.isConnectionFailure(
                new SQLException("FATAL: the database system is in recovery mode", "57P03")));
        assertTrue(PostgresSource.isConnectionFailure(
                new SQLException("FATAL: terminating connection due to administrator command", "57P01")));
        assertTrue(PostgresSource.isConnectionFailure(
                new SQLException("FATAL: sorry, too many clients already", "53300")));
        assertTrue(PostgresSource.isConnectionFailure(
                new PSQLException("Database connection failed when reading from copy", PSQLState.CONNECTION_FAILURE)));
        assertTrue(PostgresSource.isConnectionFailure(new RuntimeException("wrapped", new EOFException())));
        // 本地化消息也按 SQLSTATE 判断：源库 lc_messages 不是英文；驱动按 JVM 语言翻译自己的消息
        // （下面两条是 pgjdbc 42.7.7 在 ja / ru 下的原文，旧的按英文关键字匹配认不出来）
        assertTrue(PostgresSource.isConnectionFailure(new SQLException("致命错误: 数据库系统启动中", "57P03")));
        assertTrue(PostgresSource.isConnectionFailure(new PSQLException("127.0.0.1:5432 への接続が拒絶されました。"
                + "ホスト名とポート番号が正しいことと、postmaster がTCP/IP接続を受け付けていることを確認してください。",
                PSQLState.CONNECTION_UNABLE_TO_CONNECT)));
        assertTrue(PostgresSource.isConnectionFailure(new PSQLException("Ошибка ввода/вывода при отправке бэкенду",
                PSQLState.CONNECTION_FAILURE)));
    }

    @Test
    void otherErrorsAreNot() {
        assertFalse(PostgresSource.isConnectionFailure(
                new SQLException("ERROR: replication slot \"s\" does not exist", "42704")));
        assertFalse(PostgresSource.isConnectionFailure(
                new SQLException("ERROR: permission denied for table t", "42501")));
        assertFalse(PostgresSource.isConnectionFailure(
                new SQLException("ERROR: can no longer access replication slot \"s\"", "55000")));
    }
}
