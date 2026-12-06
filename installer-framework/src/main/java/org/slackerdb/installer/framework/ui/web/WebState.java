package org.slackerdb.installer.framework.ui.web;

import org.slackerdb.installer.framework.InstallerRuntime;
import org.slackerdb.installer.framework.engine.Action;
import org.slackerdb.installer.framework.response.ActionSpec;
import org.slackerdb.installer.framework.response.LoadResult;
import org.slackerdb.installer.framework.ui.Wizard;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Web 向导的全局状态。安装是单人、短时的作业：整个进程只有一份状态，刷新浏览器或换一个浏览器打开都能接着做。
 */
public final class WebState {

    private static volatile WebState instance;

    private final InstallerRuntime runtime;
    private final ExecutionHub hub = new ExecutionHub();
    private volatile Action<?> action;
    private volatile ActionSpec spec;
    private volatile Wizard wizard;
    private volatile Map<String, Object> attributes = new ConcurrentHashMap<>();
    private volatile int pageIndex;
    private volatile int furthestPage;
    private volatile String sourceName;

    private WebState(InstallerRuntime runtime) {
        this.runtime = runtime;
    }

    public static synchronized void init(InstallerRuntime runtime) {
        instance = new WebState(runtime);
    }

    public static WebState get() {
        WebState s = instance;
        if (s == null) {
            throw new IllegalStateException("安装程序尚未初始化（WebState.init）");
        }
        return s;
    }

    public InstallerRuntime runtime() {
        return runtime;
    }

    public ExecutionHub hub() {
        return hub;
    }

    /** 从空白开始某个动作。 */
    public synchronized void begin(Action<?> a) {
        begin(a, runtime.newSpec(a.name()), null);
    }

    /** 从加载的响应文件开始（可以不完整）。 */
    public synchronized void begin(LoadResult loaded, String fileName) {
        begin(loaded.action(), loaded.spec(), fileName);
    }

    private void begin(Action<?> a, ActionSpec s, String fileName) {
        this.action = a;
        this.spec = s;
        this.wizard = runtime.registry().wizard(a.name()).orElseGet(Wizard::create);
        this.attributes = new ConcurrentHashMap<>();
        this.pageIndex = 0;
        this.furthestPage = 0;
        this.sourceName = fileName;
    }

    public synchronized void reset() {
        action = null;
        spec = null;
        wizard = null;
        attributes = new ConcurrentHashMap<>();
        pageIndex = 0;
        furthestPage = 0;
        sourceName = null;
    }

    public Action<?> action() {
        return action;
    }

    public ActionSpec spec() {
        return spec;
    }

    public Wizard wizard() {
        return wizard;
    }

    public Map<String, Object> attributes() {
        return attributes;
    }

    public int pageIndex() {
        return pageIndex;
    }

    public synchronized void pageIndex(int i) {
        this.pageIndex = i;
        this.furthestPage = Math.max(furthestPage, i);
    }

    public int furthestPage() {
        return furthestPage;
    }

    /** 加载文件后允许直接跳到任意页（用户已有内容）。 */
    public synchronized void unlockAllPages(int count) {
        this.furthestPage = Math.max(furthestPage, count - 1);
    }

    public String sourceName() {
        return sourceName;
    }

    public boolean inWizard() {
        return action != null && spec != null;
    }
}
