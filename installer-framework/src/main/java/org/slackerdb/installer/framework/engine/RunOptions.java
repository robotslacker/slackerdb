package org.slackerdb.installer.framework.engine;

import java.util.ArrayList;
import java.util.List;

/**
 * 一次运行的选项。
 *
 * @param dryRun    只做校验、连接和安装前检查，不改动任何节点（F-RUN-03）
 * @param listeners 本次运行额外的监听器（终端输出、Web 进度）
 * @param abort     中止信号
 * @param failAt    测试用故障注入：步骤 id 等于该值时（可写成 {@code 节点:步骤id}）抛出异常
 */
public record RunOptions(boolean dryRun, List<ExecutionListener> listeners, AbortSignal abort, String failAt) {

    public RunOptions {
        listeners = List.copyOf(listeners == null ? List.of() : listeners);
        abort = abort == null ? new AbortSignal() : abort;
    }

    public static RunOptions defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private boolean dryRun;
        private final List<ExecutionListener> listeners = new ArrayList<>();
        private AbortSignal abort;
        private String failAt;

        public Builder dryRun(boolean b) {
            this.dryRun = b;
            return this;
        }

        public Builder listener(ExecutionListener l) {
            listeners.add(l);
            return this;
        }

        public Builder abort(AbortSignal a) {
            this.abort = a;
            return this;
        }

        public Builder failAt(String stepId) {
            this.failAt = stepId;
            return this;
        }

        public RunOptions build() {
            return new RunOptions(dryRun, listeners, abort, failAt);
        }
    }
}
