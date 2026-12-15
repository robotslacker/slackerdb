package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.flow.PageFlow;

import java.util.ArrayList;
import java.util.List;

/**
 * 安装页：执行安装并显示进度、每个节点的状态和日志；可以中止。在 {@link #init()} 中登记安装动作（按顺序执行）：
 *
 * <pre>
 * public class MyInstallPage extends InstallPage {
 *     public void init() {
 *         addAction(InstallFilesAction.class);   // 复制程序文件
 *         addAction(MyConfigAction.class);       // 生成配置
 *         addAction(MyServerService.class);      // 注册服务并启动
 *     }
 * }
 * </pre>
 *
 * <p>框架自动在前后加上：准备安装目录、创建数据目录（红线保护）、写安装标记。任何动作失败时，
 * 本节点上本次新建的内容会被撤销（数据目录除外）。</p>
 *
 * <p>管理类操作（在已有安装上加库、删节点……）可以重载两个钩子：</p>
 * <ul>
 *   <li>{@link #getTargetNodes()}：集群模式下只在部分节点上执行；</li>
 *   <li>{@link #isProgramInstall()}：返回 false 时不新建安装目录、不写安装标记，
 *       安装前检查改为要求目录里已有本产品的安装。</li>
 * </ul>
 */
public class InstallPage extends InstallerPage {

    private final List<Class<? extends InstallAction>> types = new ArrayList<>();
    private final List<Object> order = new ArrayList<>();

    public InstallPage() {
        setMessage(I18n.t("page.install.message"));
        enablePrev(false, false);
        enableCancel(false, false);
    }

    @Override
    protected String defaultTitle() {
        return I18n.t("page.install.title");
    }

    /** 登记一个动作（类）：每次生成计划时创建新实例并调用 init()。 */
    protected final void addAction(Class<? extends InstallAction> type) {
        types.add(type);
        order.add(type);
    }

    /** 登记一个动作（实例）：每次生成计划时调用 init()，所以 init() 应该只做“设置”。 */
    protected final void addAction(InstallAction action) {
        order.add(action);
    }

    /** 创建本次要执行的动作（框架调用）。 */
    public final List<InstallAction> getActions() {
        List<InstallAction> out = new ArrayList<>();
        for (Object o : order) {
            InstallAction a;
            if (o instanceof InstallAction inst) {
                a = inst;
            } else {
                @SuppressWarnings("unchecked")
                Class<? extends InstallAction> c = (Class<? extends InstallAction>) o;
                try {
                    a = c.getDeclaredConstructor().newInstance();
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(I18n.t("app.cannotCreateAction", c.getName(), e), e);
                }
            }
            a.init();
            out.add(a);
        }
        return out;
    }

    /**
     * 集群模式下本次要执行的节点（必须都在 {@code install.nodes} 中）。缺省返回 null：全部节点。
     * 在生成计划时调用（终端与 Web 相同），可以读取变量。本机模式下忽略。
     */
    public List<String> getTargetNodes() {
        return null;
    }

    /**
     * 本次是否安装或更新程序（缺省 true）。返回 false 表示只在<b>已有的安装</b>上操作：
     * 不新建安装目录、不写安装标记；安装前检查 {@code dir.installed} 要求目录里已有本产品同平台的安装。
     * 在生成计划时调用，可以读取变量。
     */
    public boolean isProgramInstall() {
        return true;
    }

    /** 安装是否已结束。 */
    public final boolean isFinished() {
        PageFlow.InstallRun r = flow().install();
        return r != null && r.finished();
    }

    public final boolean isSucceeded() {
        PageFlow.InstallRun r = flow().install();
        return r != null && r.succeeded();
    }

    @Override
    public void onEnter() {
        if (!isHeadless()) {
            flow().startInstall(false, null, null);
        }
    }

    @Override
    public boolean onPrev() {
        return false;
    }

    @Override
    public List<Result> frameworkChecks() {
        return isHeadless() || isFinished() ? List.of() : List.of(Result.error(I18n.t("page.install.notFinished")));
    }
}
