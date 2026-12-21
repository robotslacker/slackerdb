package org.slackerdb.installer.internal.ui.web;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.InstallerApp;
import org.slackerdb.installer.InstallerPage;
import org.slackerdb.installer.Result;
import org.slackerdb.installer.internal.InstallerRuntime;
import org.slackerdb.installer.internal.flow.Interaction;
import org.slackerdb.installer.internal.flow.PageFlow;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Web 向导的全局状态：同一时间只有一个安装流程（多个浏览器窗口看到的是同一个流程，刷新页面不会丢失进度）。
 *
 * <p>页面回调都在一个后台线程中执行（可能连接 SSH、执行检查），执行期间界面显示“处理中”。
 * 回调里的 confirm() 会阻塞后台线程，直到用户在对话框中回答。</p>
 */
public final class WebSession {

    /** 一个等待用户回答的问题。 */
    public record Question(String message, CompletableFuture<Boolean> answer) {
    }

    private static volatile InstallerApp app;
    private static volatile InstallerRuntime runtime;
    private static volatile PageFlow flow;
    private static volatile boolean busy;
    private static volatile String busyText;
    private static volatile Question question;
    private static volatile boolean exited;
    private static volatile boolean dirty;
    private static volatile long version;
    private static volatile org.slackerdb.installer.internal.flow.UninstallForm uninstallForm;
    private static final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private static final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "installer-page");
        t.setDaemon(true);
        return t;
    });
    private static final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "installer-refresh");
        t.setDaemon(true);
        return t;
    });

    static {
        ticker.scheduleAtFixedRate(() -> {
            if (dirty) {
                dirty = false;
                for (Runnable l : listeners) {
                    try {
                        l.run();
                    } catch (RuntimeException ignored) {
                        // 已关闭的页面
                    }
                }
            }
        }, 250, 250, TimeUnit.MILLISECONDS);
    }

    private WebSession() {
    }

    static void init(InstallerApp a, InstallerRuntime rt) {
        app = a;
        runtime = rt;
        restart();
    }

    /** 重新开始（丢弃当前填写的内容）。 */
    static synchronized void restart() {
        PageFlow old = flow;
        if (old != null) {
            old.close();
        }
        uninstallForm = null;
        PageFlow f = new PageFlow(app, runtime, new WebInteraction(), false);
        f.addListener(WebSession::changed);
        flow = f;
        f.start();
        changed();
    }

    public static PageFlow flow() {
        return flow;
    }

    public static InstallerRuntime runtime() {
        return runtime;
    }

    public static InstallerApp app() {
        return app;
    }

    /** 卸载页的内容；null 表示当前显示的是安装向导。 */
    public static org.slackerdb.installer.internal.flow.UninstallForm uninstallForm() {
        return uninstallForm;
    }

    /** 打开卸载页：初值取自向导里已经填写（或加载）的内容。 */
    static synchronized void openUninstall() {
        uninstallForm = org.slackerdb.installer.internal.flow.UninstallForm.from(flow);
        changed();
    }

    /** 换一份卸载内容（从响应文件填入）。 */
    static void uninstallForm(org.slackerdb.installer.internal.flow.UninstallForm form) {
        uninstallForm = form;
        changed();
    }

    /** 回到安装向导；正在卸载时不允许。 */
    static synchronized void closeUninstall() {
        PageFlow.InstallRun run = flow.uninstallRun();
        if (run != null && !run.finished()) {
            return;
        }
        flow.clearUninstall();
        uninstallForm = null;
        changed();
    }

    public static boolean busy() {
        return busy;
    }

    public static String busyText() {
        return busyText;
    }

    public static Question question() {
        return question;
    }

    public static boolean exited() {
        return exited;
    }

    /** 每次变化递增，界面用它判断是否需要重绘。 */
    public static long version() {
        return version;
    }

    static void changed() {
        version++;
        dirty = true;
    }

    static void addListener(Runnable r) {
        listeners.add(r);
    }

    static void removeListener(Runnable r) {
        listeners.remove(r);
    }

    /** 在后台线程执行一个页面操作；已有操作在执行时忽略。 */
    static synchronized void submit(String text, Runnable task) {
        if (busy) {
            return;
        }
        busy = true;
        busyText = text;
        changed();
        PageFlow f = flow;
        worker.submit(() -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                f.status(f.currentPage()).message(Result.error(I18n.t("web.error", PageFlow.rootMessage(e))));
            } finally {
                busy = false;
                busyText = null;
                changed();
            }
        });
    }

    /** 回答当前问题。 */
    static void answer(boolean yes) {
        Question q = question;
        if (q != null) {
            question = null;
            q.answer().complete(yes);
            changed();
        }
    }

    /** 结束安装程序进程。 */
    static void exit() {
        exited = true;
        changed();
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            PageFlow f = flow;
            if (f != null) {
                f.close();
            }
            System.exit(0);
        }, "installer-exit");
        t.setDaemon(false);
        t.start();
    }

    /** Web 的交互方式：确认问题弹对话框并等待回答；消息显示在页面上。 */
    private static final class WebInteraction implements Interaction {
        @Override
        public boolean confirm(String message) {
            Question q = new Question(message, new CompletableFuture<>());
            question = q;
            changed();
            try {
                return q.answer().get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (ExecutionException e) {
                return false;
            }
        }

        @Override
        public void message(InstallerPage page, Result.Level level, String message) {
            PageFlow f = flow;
            Result r = switch (level) {
                case ERROR -> Result.error(message);
                case WARN -> Result.warn(message);
                default -> Result.info(message);
            };
            f.status(page).message(r);
            changed();
        }
    }
}
