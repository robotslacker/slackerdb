package org.slackerdb.installer.framework.ui;

import com.vaadin.flow.component.UI;
import org.slackerdb.installer.framework.InstallerRuntime;
import org.slackerdb.installer.framework.engine.Action;
import org.slackerdb.installer.framework.response.ActionSpec;
import org.slackerdb.installer.framework.response.DeploymentSpec;
import org.slackerdb.installer.framework.response.ValidationErrors;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 页面上下文：当前动作、模型、运行环境，以及刷新、后台执行等界面工具。 */
public final class PageContext {

    private final InstallerRuntime runtime;
    private final Action<?> action;
    private final ActionSpec spec;
    private final Map<String, Object> attributes;
    private final Runnable refresh;
    private volatile ValidationErrors errors = new ValidationErrors();

    public PageContext(InstallerRuntime runtime, Action<?> action, ActionSpec spec, Map<String, Object> attributes,
                       Runnable refresh) {
        this.runtime = runtime;
        this.action = action;
        this.spec = spec;
        this.attributes = attributes == null ? new ConcurrentHashMap<>() : attributes;
        this.refresh = refresh == null ? () -> { } : refresh;
    }

    public InstallerRuntime runtime() {
        return runtime;
    }

    public Action<?> action() {
        return action;
    }

    public ActionSpec spec() {
        return spec;
    }

    public <S extends ActionSpec> S spec(Class<S> type) {
        return type.cast(spec);
    }

    public DeploymentSpec deployment() {
        if (spec.getDeployment() == null) {
            spec.setDeployment(new DeploymentSpec());
        }
        return spec.getDeployment();
    }

    /** 向导期间保存的页面状态（如“检查已通过”），换动作或重新加载响应文件时清空。 */
    public Map<String, Object> attributes() {
        return attributes;
    }

    /** 当前要在页面上显示的校验错误。 */
    public ValidationErrors errors() {
        return errors;
    }

    public void errors(ValidationErrors e) {
        this.errors = e == null ? new ValidationErrors() : e;
    }

    /** 去掉某路径（及其子路径）的错误，例如页面自动补上了该值。 */
    public void clearErrors(String path) {
        ValidationErrors kept = new ValidationErrors();
        for (var e : errors.all()) {
            if (!ValidationErrors.pathUnder(e.path(), path)) {
                kept.add(e.path(), e.message(), e.kind());
            }
        }
        this.errors = kept;
    }

    /** 新建一个绑定到本模型的表单，并显示当前错误。 */
    public PageForm form() {
        return new PageForm(this);
    }

    /** 重新构造当前页（例如切换部署方式后，页面内容需要变化）。 */
    public void refresh() {
        refresh.run();
    }

    /** 在后台线程执行耗时操作（连接节点、运行检查），完成后在界面线程回调。 */
    public <T> void async(Supplier<T> work, Consumer<T> onDone, Consumer<Throwable> onError) {
        UI ui = UI.getCurrent();
        Thread t = new Thread(() -> {
            try {
                T r = work.get();
                ui.access(() -> onDone.accept(r));
            } catch (Throwable e) {
                ui.access(() -> onError.accept(e));
            }
        }, "installer-ui-task");
        t.setDaemon(true);
        t.start();
    }
}
