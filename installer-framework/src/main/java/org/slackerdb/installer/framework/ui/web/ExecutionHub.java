package org.slackerdb.installer.framework.ui.web;

import com.vaadin.flow.shared.Registration;
import org.slackerdb.installer.framework.InstallerRuntime;
import org.slackerdb.installer.framework.check.CheckOutcome;
import org.slackerdb.installer.framework.engine.AbortSignal;
import org.slackerdb.installer.framework.engine.Action;
import org.slackerdb.installer.framework.engine.ExecutionListener;
import org.slackerdb.installer.framework.engine.RunOptions;
import org.slackerdb.installer.framework.engine.RunReport;
import org.slackerdb.installer.framework.response.ActionSpec;
import org.slackerdb.installer.framework.response.ResponseFileWriter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 后台执行与进度广播：同一时间只允许一次执行；界面订阅后每 0.5 秒（有变化时）收到一次通知。
 */
public final class ExecutionHub {

    private static final int LOG_LINES = 1000;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final List<Runnable> subscribers = new CopyOnWriteArrayList<>();
    private final Deque<String> log = new ArrayDeque<>();
    private final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "installer-progress");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean dirty;
    private volatile RunReport report;
    private volatile Action<?> action;
    private volatile AbortSignal abort;
    private volatile boolean running;
    private volatile boolean acknowledged = true;

    public ExecutionHub() {
        ticker.scheduleAtFixedRate(() -> {
            if (dirty) {
                dirty = false;
                subscribers.forEach(r -> {
                    try {
                        r.run();
                    } catch (RuntimeException ignored) {
                        // 已关闭的页面
                    }
                });
            }
        }, 500, 500, TimeUnit.MILLISECONDS);
    }

    /** 开始执行；已有执行在进行时返回 false。 */
    public synchronized boolean start(InstallerRuntime runtime, Action<?> a, ActionSpec spec) {
        if (running) {
            return false;
        }
        running = true;
        acknowledged = false;
        action = a;
        report = null;
        abort = new AbortSignal();
        synchronized (log) {
            log.clear();
        }
        Thread t = new Thread(() -> {
            try {
                RunReport r = runtime.engine().run(a, spec, RunOptions.builder().abort(abort)
                        .listener(new Collector()).build());
                if (r.updatedSpec() != null) {
                    saveUpdated(runtime, r);
                }
                report = r;
            } catch (RuntimeException e) {
                append("*", "ERROR", "执行出错：" + e.getMessage());
            } finally {
                running = false;
                dirty = true;
            }
        }, "installer-run");
        t.setDaemon(true);
        t.start();
        return true;
    }

    private void saveUpdated(InstallerRuntime runtime, RunReport r) {
        try {
            Files.createDirectories(runtime.logsDir());
            Path p = runtime.logsDir().resolve(r.action() + "-" + LocalTime.now().format(DateTimeFormatter.ofPattern("HHmmss"))
                    + ".new.yaml");
            Files.writeString(p, ResponseFileWriter.write(r.updatedSpec(), ResponseFileWriter.Mode.SAVE,
                    ResponseFileWriter.standardHeader(runtime.product().displayName(), 0)), StandardCharsets.UTF_8);
            r.updatedSpecFile(p);
        } catch (IOException e) {
            append("*", "WARN", "保存更新后的响应文件失败：" + e.getMessage());
        }
    }

    public Registration subscribe(Runnable onChange) {
        subscribers.add(onChange);
        return () -> subscribers.remove(onChange);
    }

    public boolean running() {
        return running;
    }

    /** 有执行结果且用户还没有离开完成页。 */
    public boolean showingResult() {
        return !acknowledged;
    }

    public void acknowledge() {
        if (!running) {
            acknowledged = true;
        }
    }

    public RunReport report() {
        return report;
    }

    public Action<?> action() {
        return action;
    }

    public void abort() {
        AbortSignal a = abort;
        if (a != null) {
            a.request();
            append("*", "WARN", "已请求中止：当前步骤完成后停止，并回滚未完成的节点");
        }
    }

    public boolean abortRequested() {
        AbortSignal a = abort;
        return a != null && a.requested();
    }

    public List<String> log() {
        synchronized (log) {
            return List.copyOf(log);
        }
    }

    private void append(String node, String level, String line) {
        synchronized (log) {
            log.addLast(LocalTime.now().format(TIME) + " " + ("*".equals(node) ? "" : "[" + node + "] ")
                    + ("INFO".equals(level) ? "" : level + " ") + line);
            while (log.size() > LOG_LINES) {
                log.removeFirst();
            }
        }
        dirty = true;
    }

    /** 把执行事件收进日志，并标记有变化。 */
    private final class Collector implements ExecutionListener {
        @Override
        public void runStarted(RunReport r) {
            report = r;
            dirty = true;
        }

        @Override
        public void phase(org.slackerdb.installer.framework.engine.RunPhase phase) {
            append("*", "INFO", "== " + phase.label());
        }

        @Override
        public void nodeConnectFailed(String node, String error) {
            append(node, "ERROR", "连接失败：" + error);
        }

        @Override
        public void checkOutcome(CheckOutcome o) {
            if (o.notable()) {
                append(o.node(), o.blocking() ? "ERROR" : "WARN", o.description() + "：" + o.result().actual());
            }
        }

        @Override
        public void stepFinished(String node, int index, int total, String description, boolean ok, Duration elapsed) {
            dirty = true;
        }

        @Override
        public void log(String node, Level level, String line) {
            append(node, level.name(), line);
        }

        @Override
        public void nodeFinished(org.slackerdb.installer.framework.engine.NodeReport node) {
            dirty = true;
        }
    }
}
