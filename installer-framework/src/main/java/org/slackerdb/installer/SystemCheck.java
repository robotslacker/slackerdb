package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.flow.PageFlow;

/**
 * 一项安装前检查，在每台目标机上执行一次（只读，不能修改目标机）。在 {@link SystemCheckPage#init()} 中用
 * {@code addCheck(...)} 注册；常用检查见 {@link Checks}。
 *
 * <pre>
 * public class JavaHomeCheck extends SystemCheck {
 *     public void init() { setDescription("没有残留的 JAVA_HOME 冲突"); setWarnOnly(true); }
 *     public Result check(Host host) {
 *         return host.exists("/etc/profile.d/old-java.sh") ? Result.warn("发现旧的 Java 环境脚本") : Result.ok();
 *     }
 * }
 * </pre>
 *
 * <p>失败的级别：默认 ERROR（必须解决）；{@code setWarnOnly(true)} 时为 WARN（可以继续，也可以在响应文件
 * {@code checks.override.<id>: ignore} 中豁免）。</p>
 */
public abstract class SystemCheck {

    private final PageFlow flow;
    private String id;
    private String description;
    private String hint;
    private boolean warnOnly;

    protected SystemCheck() {
        this.flow = PageFlow.current();
        this.id = getClass().getSimpleName();
        this.description = id;
    }

    /** 注册后调用一次。 */
    public void init() {
    }

    /** 在一台目标机上执行检查；通过时可以返回 {@code Result.info("实测值")} 显示实测情况。 */
    public abstract Result check(Host host);

    protected final void setId(String id) {
        this.id = id;
    }

    protected final void setDescription(String description) {
        this.description = description;
    }

    /** 未通过时给用户的处理建议。 */
    protected final void setHint(String hint) {
        this.hint = hint;
    }

    protected final void setWarnOnly(boolean warnOnly) {
        this.warnOnly = warnOnly;
    }

    public final String getId() {
        return id;
    }

    public final String getDescription() {
        return description;
    }

    public final String getHint() {
        return hint;
    }

    public final boolean isWarnOnly() {
        return warnOnly;
    }

    /** 取消息资源（见 {@link Messages}）。 */
    protected final String msg(String key, Object... args) {
        return I18n.t(key, args);
    }

    protected final String getString(String key) {
        return flow.vars().getString(key);
    }

    protected final Integer getInt(String key) {
        return flow.vars().getInt(key);
    }

    protected final boolean getBool(String key) {
        return flow.vars().getBool(key);
    }

    /** “节点目录”字段的值（见 {@link NodeDirs}）。 */
    protected final java.util.List<NodeDirs> getNodeDirs(String key) {
        return flow.vars().getNodeDirs(key);
    }

    /** 集群部署（{@code install.mode: cluster}）。 */
    protected final boolean isCluster() {
        return "cluster".equals(flow.vars().getString(DeploymentModePage.MODE));
    }

    /** 返回自己，便于链式调用：{@code addCheck(Checks.memory("8GB").warnOnly())}。 */
    public final SystemCheck warnOnly() {
        this.warnOnly = true;
        return this;
    }

    /** 修改说明。 */
    public final SystemCheck describedAs(String description) {
        this.description = description;
        return this;
    }
}
