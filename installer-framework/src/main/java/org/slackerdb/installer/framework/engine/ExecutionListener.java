package org.slackerdb.installer.framework.engine;

import org.slackerdb.installer.framework.check.CheckOutcome;

import java.time.Duration;

/**
 * 执行事件（F-ENG-06）。终端输出和 Web 进度页订阅的是同一套事件。
 * 事件可能来自多个线程（节点并行执行），实现必须线程安全。
 */
public interface ExecutionListener {

    enum Level { INFO, WARN, ERROR }

    default void runStarted(RunReport report) {
    }

    default void phase(RunPhase phase) {
    }

    default void nodeConnected(NodeReport node) {
    }

    default void nodeConnectFailed(String node, String error) {
    }

    default void checkOutcome(CheckOutcome outcome) {
    }

    default void stepStarted(String node, int index, int total, String description) {
    }

    default void stepFinished(String node, int index, int total, String description, boolean ok, Duration elapsed) {
    }

    default void log(String node, Level level, String line) {
    }

    default void nodeFinished(NodeReport node) {
    }

    default void runFinished(RunReport report) {
    }
}
