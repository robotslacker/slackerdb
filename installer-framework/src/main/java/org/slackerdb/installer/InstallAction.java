package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.flow.PageFlow;

import java.util.List;

/**
 * 安装动作的基类：在每个目标节点上执行一次。在 {@link InstallPage#init()} 中用 {@code addAction(XxxAction.class)} 注册。
 *
 * <pre>
 * public class InitDatabaseAction extends InstallAction {
 *     public void init() { setDisplayName("初始化数据库"); }
 *     public void execute(ActionContext ctx) {
 *         if (ctx.exists("${db.dataDir}/catalog.db")) { ctx.log("已有数据，跳过"); return; }
 *         ctx.exec("${installDir}/bin/admin", "init", "--data", "${db.dataDir}");
 *     }
 * }
 * </pre>
 *
 * <p>失败（抛异常）时，框架撤销本节点上本次新建的内容（数据目录除外）。需要额外撤销逻辑时，
 * 在 execute 中调用 {@link ActionContext#onRollback}，或重载 {@link #rollback}。</p>
 *
 * <p>框架提供的动作：{@link InstallFilesAction}、{@link RenderTemplateAction}、{@link EditConfigAction}、
 * {@link ServiceAction}、{@link ExecAction}。</p>
 */
public abstract class InstallAction {

    private final PageFlow flow;
    private String id;
    private String displayName;
    private boolean waitForAllNodes;

    protected InstallAction() {
        this.flow = PageFlow.current();
        this.id = getClass().getSimpleName();
    }

    // ------------------------------------------------------------------ 回调

    /** 生成计划前调用一次：设置名称和参数。此时变量已经确定，可以读取。 */
    public void init() {
    }

    /** 是否执行（例如：没有选某个组件就不执行）。 */
    public boolean isEnabled() {
        return true;
    }

    /** 在一个节点上执行。 */
    public abstract void execute(ActionContext ctx) throws Exception;

    /**
     * 本动作（或其后的动作）失败、需要回滚时调用。框架已经会撤销通过 {@link ActionContext} 新建的文件、目录和服务，
     * 只有做了框架不知道的修改时才需要重载。
     */
    public void rollback(ActionContext ctx) throws Exception {
    }

    /** 计划中显示的一行说明。 */
    public String describe() {
        return displayName != null ? displayName : id;
    }

    // ------------------------------------------------------------------ 工具

    protected final void setDisplayName(String name) {
        this.displayName = name;
    }

    /**
     * 本动作依赖其他节点上前面的动作（例如集群服务要全部节点都启动后才可用）：全部节点都完成前面的动作后才开始。
     * 有节点在此之前失败时，其余节点也不再继续，撤销各自本次的修改。
     */
    protected final void setWaitForAllNodes(boolean wait) {
        this.waitForAllNodes = wait;
    }

    public final boolean isWaitForAllNodes() {
        return waitForAllNodes;
    }

    /** 动作 id（日志与测试中的故障注入用），默认是类名。 */
    protected final void setId(String id) {
        this.id = id;
    }

    public final String getId() {
        return id;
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

    protected final List<String> getList(String key) {
        return flow.vars().getList(key);
    }

    /** “节点目录”字段的值（见 {@link NodeDirs}）。 */
    protected final List<NodeDirs> getNodeDirs(String key) {
        return flow.vars().getNodeDirs(key);
    }

    /** 是否选择了某个组件（组件 id 见 components.yaml）。 */
    protected final boolean isComponentSelected(String componentId) {
        return flow.spec().getDeployment().getComponents().contains(componentId);
    }

    /** 取消息资源（见 {@link Messages}）。 */
    protected final String msg(String key, Object... args) {
        return I18n.t(key, args);
    }

    protected final boolean isCluster() {
        return flow.isCluster();
    }

    /**
     * 目标机是 Windows：本机模式看本机；集群模式要求已连接的节点全部是 Windows（节点还没连接时为 false）。
     * 安装动作里要按节点判断时用 {@link ActionContext#isWindows()}。
     */
    protected final boolean isWindows() {
        return flow.targetsAreWindows();
    }
}
