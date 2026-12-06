package org.slackerdb.installer.framework.engine;

import org.slackerdb.installer.framework.check.CheckOutcome;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

/** 把多个监听器合成一个；单个监听器抛异常不影响执行与其他监听器。 */
final class Listeners implements ExecutionListener {

    private final List<ExecutionListener> all;

    Listeners(List<ExecutionListener> all) {
        this.all = List.copyOf(all);
    }

    private void each(Consumer<ExecutionListener> c) {
        for (ExecutionListener l : all) {
            try {
                c.accept(l);
            } catch (RuntimeException ignored) {
                // 监听器错误不能影响安装
            }
        }
    }

    @Override
    public void runStarted(RunReport report) {
        each(l -> l.runStarted(report));
    }

    @Override
    public void phase(RunPhase phase) {
        each(l -> l.phase(phase));
    }

    @Override
    public void nodeConnected(NodeReport node) {
        each(l -> l.nodeConnected(node));
    }

    @Override
    public void nodeConnectFailed(String node, String error) {
        each(l -> l.nodeConnectFailed(node, error));
    }

    @Override
    public void checkOutcome(CheckOutcome outcome) {
        each(l -> l.checkOutcome(outcome));
    }

    @Override
    public void stepStarted(String node, int index, int total, String description) {
        each(l -> l.stepStarted(node, index, total, description));
    }

    @Override
    public void stepFinished(String node, int index, int total, String description, boolean ok, Duration elapsed) {
        each(l -> l.stepFinished(node, index, total, description, ok, elapsed));
    }

    @Override
    public void log(String node, Level level, String line) {
        each(l -> l.log(node, level, line));
    }

    @Override
    public void nodeFinished(NodeReport node) {
        each(l -> l.nodeFinished(node));
    }

    @Override
    public void runFinished(RunReport report) {
        each(l -> l.runFinished(report));
    }
}
