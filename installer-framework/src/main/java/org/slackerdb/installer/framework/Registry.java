package org.slackerdb.installer.framework;

import org.slackerdb.installer.framework.check.Check;
import org.slackerdb.installer.framework.engine.Action;
import org.slackerdb.installer.framework.engine.ExecutionListener;
import org.slackerdb.installer.framework.service.ServiceManager;
import org.slackerdb.installer.framework.service.SystemdServiceManager;
import org.slackerdb.installer.framework.service.WinswServiceManager;
import org.slackerdb.installer.framework.target.Platform;
import org.slackerdb.installer.framework.target.Platforms;
import org.slackerdb.installer.framework.ui.Wizard;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 产品在 {@link InstallerApplication#register} 中注册的一切。 */
public final class Registry {

    private final Map<String, Action<?>> actions = new LinkedHashMap<>();
    private final List<Check> checks = new ArrayList<>();
    private final Map<String, Wizard> wizards = new LinkedHashMap<>();
    private final List<ServiceManager> serviceManagers = new ArrayList<>();
    private final List<ExecutionListener> listeners = new ArrayList<>();

    public Registry() {
        serviceManagers.add(new SystemdServiceManager());
        serviceManagers.add(new WinswServiceManager());
    }

    public Registry action(Action<?> action) {
        if (actions.putIfAbsent(action.name(), action) != null) {
            throw new IllegalArgumentException("动作重复注册：" + action.name());
        }
        return this;
    }

    /** 全局检查：加入每个动作的计划（按 {@code appliesTo} 过滤）。只对某个动作生效的检查请在其 plan() 中添加。 */
    public Registry check(Check check) {
        checks.add(check);
        return this;
    }

    /** 某个动作的 Web 向导。没有注册向导的动作在 Web 中只能加载完整响应文件后直接到摘要页。 */
    public Registry wizard(String actionName, Wizard wizard) {
        wizards.put(actionName, wizard);
        return this;
    }

    /** 新的服务托管方式；排在内置实现之前，优先匹配。 */
    public Registry serviceManager(ServiceManager manager) {
        serviceManagers.addFirst(manager);
        return this;
    }

    public Registry platform(Platform platform) {
        Platforms.register(platform);
        return this;
    }

    public Registry listener(ExecutionListener listener) {
        listeners.add(listener);
        return this;
    }

    public Collection<Action<?>> actions() {
        return actions.values();
    }

    public Optional<Action<?>> action(String name) {
        return Optional.ofNullable(name == null ? null : actions.get(name));
    }

    public List<Check> checks() {
        return List.copyOf(checks);
    }

    public Optional<Wizard> wizard(String actionName) {
        return Optional.ofNullable(wizards.get(actionName));
    }

    public List<ServiceManager> serviceManagers() {
        return List.copyOf(serviceManagers);
    }

    public Optional<ServiceManager> serviceManagerFor(Platform platform) {
        return serviceManagers.stream().filter(m -> m.supports(platform)).findFirst();
    }

    public Optional<ServiceManager> serviceManager(String id) {
        return serviceManagers.stream().filter(m -> m.id().equals(id)).findFirst();
    }

    public List<ExecutionListener> listeners() {
        return List.copyOf(listeners);
    }
}
