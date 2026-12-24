package org.slackerdb.installer;

import org.slackerdb.installer.internal.config.Templates;
import org.slackerdb.installer.internal.engine.Engine;
import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.step.Distribution;
import org.slackerdb.installer.internal.step.Steps;
import org.slackerdb.installer.internal.flow.PageFlow;
import org.slackerdb.installer.internal.journal.WritePolicy;
import org.slackerdb.installer.internal.step.StepContext;
import org.slackerdb.installer.internal.step.StepException;
import org.slackerdb.installer.internal.target.ExecResult;
import org.slackerdb.installer.internal.target.PathKind;
import org.slackerdb.installer.internal.target.TargetPaths;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 安装动作在<b>一个节点</b>上执行时可以用的一切：读变量、文件操作、执行命令、日志。
 *
 * <p>通过它做的修改都会自动记账：安装失败时，本次新建的文件和目录、注册的服务会被撤销；
 * 数据目录（{@code .dataDirectory()} 字段、{@link #createDataDirectory}）永远不会被删除或移动。</p>
 *
 * <p>字符串参数中的 {@code ${变量}} 会被替换，可用：所有安装变量（如 {@code ${db.port}}）以及
 * {@code ${installDir}}、{@code ${node}}、{@code ${platform}}、{@code ${user}}、{@code ${product}}、{@code ${version}}。</p>
 */
public final class ActionContext {

    private final PageFlow flow;
    private final StepContext ctx;

    /** 由框架创建。 */
    public ActionContext(PageFlow flow, StepContext ctx) {
        this.flow = flow;
        this.ctx = ctx;
    }

    StepContext step() {
        return ctx;
    }

    // ------------------------------------------------------------------ 环境

    /** 当前节点名（本机为 {@code local}）。 */
    public String node() {
        return ctx.node();
    }

    /** 当前节点的角色（集群模式下 {@code install.roles.<节点>}）。 */
    public List<String> roles() {
        return ctx.roles();
    }

    /** 当前节点要安装的组件。 */
    public List<String> components() {
        return ctx.components();
    }

    public boolean isWindows() {
        return ctx.platform().isWindows();
    }

    /** 能否直接执行 root/管理员命令；不能时 {@link #execPrivileged} 会写入 root 脚本。 */
    public boolean canElevate() {
        return ctx.target().privilege().canElevate();
    }

    public String installDir() {
        return ctx.installDir();
    }

    /** 安装目录下的路径。 */
    public String path(String relative) {
        return ctx.installPath(relative);
    }

    /** 用户请求了中止（长时间操作可以自己检查并提前结束）。 */
    public boolean isAborted() {
        return ctx.abortRequested();
    }

    // ------------------------------------------------------------------ 变量

    /** {@code install.dir} 是当前节点的程序目录。 */
    public String getString(String key) {
        return PageFlow.DIR.equals(key) ? installDir() : flow.vars().getString(key);
    }

    public Integer getInt(String key) {
        return flow.vars().getInt(key);
    }

    public boolean getBool(String key) {
        return flow.vars().getBool(key);
    }

    public List<String> getList(String key) {
        return flow.vars().getList(key);
    }

    /** 模板可用的全部变量。 */
    public Map<String, Object> templateVars() {
        Map<String, Object> m = new LinkedHashMap<>(ctx.templateVars());
        if (ctx.spec() instanceof org.slackerdb.installer.internal.flow.VarSpec vs) {
            m.putAll(vs.templateVars());
            m.put(PageFlow.DIR, installDir());
        }
        return m;
    }

    /** 替换字符串中的 {@code ${变量}}。 */
    public String expand(String text) {
        return text == null ? null : Templates.render(text, templateVars());
    }

    // ------------------------------------------------------------------ 文件

    public boolean exists(String path) {
        return ctx.target().exists(expand(path));
    }

    public boolean isDirectory(String path) {
        return ctx.target().isDirectory(expand(path));
    }

    public String readText(String path) {
        return ctx.files().read(expand(path));
    }

    /** 创建目录（含上级）；新建的目录失败时会被删除。 */
    public void mkdirs(String path) {
        ctx.files().mkdirs(abs(path), PathKind.PROGRAM);
    }

    /** 创建数据目录（如已存在则只登记保护）：永远不会被框架删除。 */
    public void createDataDirectory(String path) {
        ctx.files().mkdirs(abs(path), PathKind.DATA);
    }

    /** 目录下的文件名（不含路径）；目录不存在时为空。路径可以相对安装目录。 */
    public List<String> list(String dir) {
        String p = abs(dir);
        return ctx.target().isDirectory(p) ? ctx.target().list(p) : List.of();
    }

    /** 写文本文件（覆盖）。路径可以相对安装目录。 */
    public void writeText(String path, String content) {
        ctx.files().write(abs(path), content, WritePolicy.OVERWRITE);
    }

    /** 文件不存在时才写（可重复安装时不覆盖用户改过的配置）。返回是否写入。 */
    public boolean writeTextIfAbsent(String path, String content) {
        return ctx.files().write(abs(path), content, WritePolicy.CREATE_ONLY);
    }

    public void copy(String from, String to) {
        ctx.files().copy(abs(from), abs(to), WritePolicy.OVERWRITE);
    }

    public void move(String from, String to) {
        ctx.files().move(abs(from), abs(to));
    }

    /** 删除文件；拒绝删除数据目录及其下的内容。 */
    public void delete(String path) {
        ctx.files().delete(abs(path));
    }

    /**
     * 把安装程序所在机器上的文件或目录分发到当前节点（集群模式下每个节点各执行一次）。
     *
     * <ul>
     *   <li>源是文件：上传为 {@code dest}；{@code dest} 是已存在的目录时放进该目录。</li>
     *   <li>源是目录：在本机打成 tar.gz，上传、校验 SHA-256 后在节点上解压到 {@code dest}（目录内容合并进去，
     *       同名文件覆盖），再删除压缩包。</li>
     * </ul>
     *
     * <p>本机安装时不经过网络，直接复制/解压。新建的目标目录和新出现的顶层文件、目录在失败时撤销。</p>
     *
     * @param source 本机路径；相对路径相对安装包目录（{@code install.sh} 所在目录）
     * @param dest   节点上的路径；相对路径相对安装目录，可以用 {@code ${变量}}
     */
    public void distribute(String source, String dest) {
        Distribution.distribute(ctx, java.nio.file.Path.of(expand(source)), abs(dest));
    }

    /** 渲染 classpath 上的模板（{@code ${变量}} 占位）。 */
    public String renderTemplate(String resource) {
        return Templates.render(Templates.load(flow.runtime().resourceLoader(), resource), templateVars());
    }

    private String abs(String path) {
        String p = expand(path);
        return TargetPaths.isAbsolute(p) ? p : ctx.installPath(p);
    }

    // ------------------------------------------------------------------ 命令

    /** 执行命令，失败时抛异常（动作失败、触发回滚）。参数中的 {@code ${变量}} 会被替换。返回标准输出。 */
    public String exec(String... command) {
        List<String> cmd = expandAll(command);
        ExecResult r = ctx.target().exec(cmd, Duration.ofMinutes(30));
        if (!r.ok()) {
            throw new StepException(r.describeFailure(String.join(" ", cmd)));
        }
        return r.stdout();
    }

    /** 执行命令，不论成败都返回结果。 */
    public Host.ExecOutput tryExec(String... command) {
        ExecResult r = ctx.target().exec(expandAll(command), Duration.ofMinutes(30));
        return new Host.ExecOutput(r.exitCode(), r.stdout(), r.stderr());
    }

    /**
     * 以 root/管理员执行。没有权限时写入 root 脚本（安装结束时告诉用户手工执行），不算失败。
     *
     * @return true 已执行；false 已写入 root 脚本
     */
    public boolean execPrivileged(String description, String... command) {
        return ctx.privileged(description, expandAll(command));
    }

    private List<String> expandAll(String... command) {
        return java.util.Arrays.stream(command).map(this::expand).toList();
    }

    // ------------------------------------------------------------------ 服务

    /**
     * 启动服务（已在运行时重启）。没有 root/管理员权限时命令写入 root 脚本，不算失败。
     * 注册服务请用 {@link ServiceAction}。
     */
    public void startService(String name) {
        Steps.startService(name).execute(ctx);
    }

    /** 停止服务。没有权限时写入 root 脚本。 */
    public void stopService(String name) {
        Steps.stopService(name).execute(ctx);
    }

    /**
     * 停止并注销服务，同时从安装目录的服务登记（{@code .install/services}）中去掉它，卸载时不再处理。
     * 服务不存在时只记日志。没有权限时命令写入 root 脚本。注销不会被回滚。
     */
    public void unregisterService(String name) {
        try {
            Steps.stopService(name).execute(ctx);
        } catch (RuntimeException e) {
            ctx.log().warn(I18n.t("action.service.stopFailed"), name, e.getMessage());
        }
        Steps.unregisterService(name).execute(ctx);
        List<Engine.ServiceRef> refs = Engine.readServices(ctx.target(), ctx.installDir());
        if (refs.stream().anyMatch(r -> r.name().equals(name))) {
            List<String> left = refs.stream().filter(r -> !r.name().equals(name))
                    .map(r -> r.name() + " " + r.managerId()).toList();
            ctx.files().write(ctx.installPath(Engine.SERVICES_FILE),
                    I18n.t("engine.servicesFile", String.join("\n", left)), WritePolicy.OVERWRITE);
        }
    }

    /**
     * 删除本节点上的整个安装：停止并注销安装时登记的全部服务，再删除安装目录（只删除带安装标记的目录，
     * 登记为数据的路径一律保留）。
     *
     * <p>没有 root/管理员权限时，注销命令写入 root 脚本，安装目录<b>暂不删除</b>（服务的可执行文件还在里面），
     * 返回 false；用户执行脚本后再手工删除目录。删除不会被回滚，请把它放在最后一个动作。</p>
     *
     * @return true 已删除；false 等待用户执行 root 脚本
     */
    public boolean removeInstallation() {
        Steps.uninstallServices().execute(ctx);
        Steps.deleteInstallDir().execute(ctx);
        return !Boolean.TRUE.equals(ctx.vars().get(Steps.UNINSTALL_DEFERRED));
    }

    // ------------------------------------------------------------------ 撤销与日志

    /** 登记一项撤销操作：安装失败回滚时调用（逆序）。 */
    public void onRollback(String description, Runnable undo) {
        ctx.journal().customUndo(description, undo);
    }

    public void log(String message) {
        ctx.log().info("{}", message);
    }

    public void warn(String message) {
        ctx.log().warn("{}", message);
    }
}
