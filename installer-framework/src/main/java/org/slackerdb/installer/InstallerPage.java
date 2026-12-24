package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.flow.PageFlow;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 所有页面的基类。产品继承某个默认页面（{@link WelcomePage}、{@link SelectSoftwareTargetPage} ……），
 * 只重载需要改的部分。
 *
 * <h2>两类方法</h2>
 * <ul>
 *   <li><b>public 回调</b>：由框架在合适的时机调用，<b>你来重载</b>：
 *       {@link #init()}、{@link #isVisible()}、{@link #onEnter()}、{@link #validate()}、{@link #onNext()}、
 *       {@link #onPrev()}、{@link #onCancel()}。</li>
 *   <li><b>protected final 工具</b>：在回调里<b>调用</b>：文案（{@code setTitle}/{@code setMessage}）、
 *       按钮（{@code enableNext(visible, enabled)} ……）、字段（{@code addTextField} ……）、
 *       变量（{@code getString}/{@code set}）、环境（{@code host()}/{@code isCluster()}）、交互（{@code confirm}）。</li>
 * </ul>
 *
 * <h2>点“下一步”时框架做什么</h2>
 * <ol>
 *   <li>校验本页可见字段：必填、格式（端口、整数、路径、大小……）；</li>
 *   <li>调用 {@link #validate()}（你的业务规则）；</li>
 *   <li>执行默认页面自带的检查（如程序目录页的 {@code checkUid}/{@code checkAccess}，在每台目标机上各一次）；</li>
 *   <li>有 ERROR 停在本页并标出问题；只有 WARN 时询问是否继续；</li>
 *   <li>{@link #confirmation()} 返回了问题时询问用户；</li>
 *   <li>调用 {@link #onNext()}，返回 false 停在本页。</li>
 * </ol>
 * <p>终端模式（{@code install.sh -f}）不显示界面，但按同样的顺序“虚拟地”走一遍所有页面，所以回调里只能根据变量和
 * {@link Host} 做判断。回调都在后台线程执行，可以做耗时操作（Web 会显示“处理中”）。</p>
 *
 * <p>页面由框架创建（无参构造），不要自己 new。</p>
 */
public abstract class InstallerPage {

    /** 页脚按钮。 */
    public enum Button { PREV, NEXT, FINISH, CANCEL }

    /** 按钮状态：是否显示、是否可点。 */
    public record ButtonState(boolean visible, boolean enabled) {
    }

    private final PageFlow flow;
    private String title;
    private String message;
    private String nextLabel;
    private final Map<Button, ButtonState> buttons = new EnumMap<>(Button.class);
    private final List<Field> fields = new ArrayList<>();

    protected InstallerPage() {
        this.flow = PageFlow.current();
        this.title = defaultTitle();
        buttons.put(Button.PREV, new ButtonState(true, true));
        buttons.put(Button.NEXT, new ButtonState(true, true));
        buttons.put(Button.FINISH, new ButtonState(false, false));
        buttons.put(Button.CANCEL, new ButtonState(true, true));
    }

    // ================================================================== 回调：重载它们

    /** 页面创建后调用一次：设置文案、默认值，声明字段。不要在这里访问目标机。 */
    public void init() {
    }

    /** 是否显示本页；返回 false 时整页跳过（不显示、不校验）。每次翻页都会重新判断。 */
    public boolean isVisible() {
        return true;
    }

    /** 每次进入本页时调用。 */
    public void onEnter() {
    }

    /** 本页的业务校验。字段的必填和格式已经由框架检查过。 */
    public Result validate() {
        return Result.ok();
    }

    /**
     * 继续之前要用户确认的问题；不需要确认时返回 null。校验通过后、{@link #onNext()} 之前询问，回答“否”停在本页。
     * 加载响应文件后的快进也会停在需要确认的页面；终端模式要加 {@code --yes} 才继续。
     */
    public String confirmation() {
        return null;
    }

    /**
     * 校验都通过后调用，加载响应文件后快进经过本页时也调用；返回 false 停在本页（可以先调用 {@link #error(String)} 说明原因）。
     * 要用户确认的问题请放在 {@link #confirmation()}。
     */
    public boolean onNext() {
        return true;
    }

    /** 点“上一步”时调用；返回 false 阻止后退。 */
    public boolean onPrev() {
        return true;
    }

    /** 点“取消”时调用；返回 true 退出安装程序。 */
    public boolean onCancel() {
        return confirm(I18n.t("page.cancel.confirm"));
    }

    /**
     * 默认页面自带的检查（程序目录页的 checkUid/checkAccess、节点页的连通性……）。
     * 产品一般不需要重载它，而是重载各默认页面提供的 {@code checkXxx} 方法。
     */
    public List<Result> frameworkChecks() {
        return List.of();
    }

    /** 默认标题；默认页面各自提供。 */
    protected String defaultTitle() {
        return I18n.t("page.default.title");
    }

    // ================================================================== 显示

    protected final void setTitle(String title) {
        this.title = title;
        flow.changed();
    }

    /** 标题下方的说明文字，可以多行。 */
    protected final void setMessage(String message) {
        this.message = message;
        flow.changed();
    }

    /** “下一步”按钮的文字，如“开始安装”。 */
    protected final void setNextLabel(String label) {
        this.nextLabel = label;
        flow.changed();
    }

    protected final void enablePrev(boolean visible, boolean enabled) {
        button(Button.PREV, visible, enabled);
    }

    protected final void enableNext(boolean visible, boolean enabled) {
        button(Button.NEXT, visible, enabled);
    }

    protected final void enableFinish(boolean visible, boolean enabled) {
        button(Button.FINISH, visible, enabled);
    }

    protected final void enableCancel(boolean visible, boolean enabled) {
        button(Button.CANCEL, visible, enabled);
    }

    private void button(Button b, boolean visible, boolean enabled) {
        synchronized (buttons) {
            buttons.put(b, new ButtonState(visible, enabled));
        }
        flow.changed();
    }

    public final String getTitle() {
        return title;
    }

    public final String getMessage() {
        return message;
    }

    /** 为空表示用默认文字“下一步”。 */
    public final String getNextLabel() {
        return nextLabel;
    }

    public final ButtonState getButton(Button b) {
        synchronized (buttons) {
            return buttons.get(b);
        }
    }

    /** 本页声明的字段（按声明顺序）。 */
    public final List<Field> getFields() {
        return List.copyOf(fields);
    }

    // ================================================================== 字段

    protected final Field addTextField(String key, String label) {
        return add(key, label, Field.Type.TEXT);
    }

    /** 同 {@link #addTextField(String, String)}，标签取消息 {@code <key>.label}。 */
    protected final Field addTextField(String key) {
        return addTextField(key, null);
    }

    protected final Field addTextArea(String key, String label) {
        return add(key, label, Field.Type.TEXTAREA);
    }

    /** 同 {@link #addTextArea(String, String)}，标签取消息 {@code <key>.label}。 */
    protected final Field addTextArea(String key) {
        return addTextArea(key, null);
    }

    protected final Field addIntegerField(String key, String label) {
        return add(key, label, Field.Type.INTEGER);
    }

    /** 同 {@link #addIntegerField(String, String)}，标签取消息 {@code <key>.label}。 */
    protected final Field addIntegerField(String key) {
        return addIntegerField(key, null);
    }

    /** 端口（1-65535）。 */
    protected final Field addPortField(String key, String label) {
        return add(key, label, Field.Type.PORT);
    }

    /** 同 {@link #addPortField(String, String)}，标签取消息 {@code <key>.label}。 */
    protected final Field addPortField(String key) {
        return addPortField(key, null);
    }

    protected final Field addCheckbox(String key, String label) {
        return add(key, label, Field.Type.BOOLEAN).defaultValue(false);
    }

    /** 同 {@link #addCheckbox(String, String)}，标签取消息 {@code <key>.label}。 */
    protected final Field addCheckbox(String key) {
        return addCheckbox(key, null);
    }

    /** 单选。用 {@code .choice(值, 标签)} 添加选项。 */
    protected final Field addChoice(String key, String label) {
        return add(key, label, Field.Type.CHOICE);
    }

    /** 同 {@link #addChoice(String, String)}，标签取消息 {@code <key>.label}。 */
    protected final Field addChoice(String key) {
        return addChoice(key, null);
    }

    /** 目标机上的目录（绝对路径）。数据目录请加 {@code .dataDirectory()}。 */
    protected final Field addDirectoryField(String key, String label) {
        return add(key, label, Field.Type.DIRECTORY);
    }

    /** 同 {@link #addDirectoryField(String, String)}，标签取消息 {@code <key>.label}。 */
    protected final Field addDirectoryField(String key) {
        return addDirectoryField(key, null);
    }

    protected final Field addFileField(String key, String label) {
        return add(key, label, Field.Type.FILE);
    }

    /** 同 {@link #addFileField(String, String)}，标签取消息 {@code <key>.label}。 */
    protected final Field addFileField(String key) {
        return addFileField(key, null);
    }

    /** 容量，如 512MB、4GB。 */
    protected final Field addSizeField(String key, String label) {
        return add(key, label, Field.Type.SIZE);
    }

    /** 同 {@link #addSizeField(String, String)}，标签取消息 {@code <key>.label}。 */
    protected final Field addSizeField(String key) {
        return addSizeField(key, null);
    }

    /** 敏感值：界面不回显，保存响应文件时不写明文，日志打码；可以填 {@code ${env:NAME}}。 */
    protected final Field addPasswordField(String key, String label) {
        return add(key, label, Field.Type.PASSWORD);
    }

    /** 同 {@link #addPasswordField(String, String)}，标签取消息 {@code <key>.label}。 */
    protected final Field addPasswordField(String key) {
        return addPasswordField(key, null);
    }

    /** 列表（每行一项，或用逗号分隔）。 */
    protected final Field addListField(String key, String label) {
        return add(key, label, Field.Type.LIST);
    }

    /** 同 {@link #addListField(String, String)}，标签取消息 {@code <key>.label}。 */
    protected final Field addListField(String key) {
        return addListField(key, null);
    }

    /** 一段说明文字。 */
    protected final Field addLabel(String text) {
        return add("label." + fields.size(), text, Field.Type.LABEL);
    }

    /** 小标题。 */
    protected final Field addSection(String title) {
        return add("section." + fields.size(), title, Field.Type.SECTION);
    }

    /** 节点列表：逐个添加，每个节点有自己的操作系统、登录方式和程序目录，见 {@link Node}。 */
    protected final Field addNodesField(String key, String label) {
        return add(key, label, Field.Type.NODES);
    }

    /**
     * 选择全部或部分节点，并为每个选中的节点填写一个或多个目录，见 {@link NodeDirs}。用于只装在部分节点上的服务。
     * 缺省选中全部节点。可选节点是 {@code install.nodes}，所以页面要放在节点页之后。
     */
    protected final Field addNodeDirsField(String key, String label) {
        return add(key, label, Field.Type.NODE_DIRS).defaultValueFrom(() -> getNodes().stream().map(NodeDirs::of).toList());
    }

    /**
     * 按钮，如“测试连接”：点击后在后台执行 {@code handler}，返回的消息显示在本页（{@link Result#info} 为普通提示）。
     * 只读操作，不要修改目标机。终端模式没有按钮，必须做的检查请放在 {@link #validate()} 或系统检查里。
     */
    protected final Field addButton(String label, java.util.function.Supplier<Result> handler) {
        return add("button." + fields.size(), label, Field.Type.BUTTON).handler(handler);
    }

    private Field add(String key, String label, Field.Type type) {
        Field f = new Field(key, label != null ? label : I18n.t(key + ".label"), type);
        if (I18n.has(key + ".help")) {
            f.help(I18n.t(key + ".help"));
        }
        if (I18n.has(key + ".placeholder")) {
            f.placeholder(I18n.t(key + ".placeholder"));
        }
        fields.add(f);
        flow.vars().declare(f, getClass().getSimpleName());
        return f;
    }

    // ================================================================== 消息

    /**
     * 取消息资源：当前语言的 {@code key}，{@code {0}}、{@code {1}}…… 依次替换为参数（见 {@link Messages}）。
     * 切换语言时页面会重新创建、重新执行 {@code init()}，所以在 init 里取的文字也会更新。
     */
    protected final String msg(String key, Object... args) {
        return I18n.t(key, args);
    }

    /** 当前界面语言。 */
    protected final Language getLanguage() {
        return I18n.language();
    }

    // ================================================================== 变量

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

    protected final void set(String key, Object value) {
        flow.vars().set(key, value);
    }

    /** 整张变量表。 */
    protected final Variables vars() {
        return flow.vars();
    }

    // ================================================================== 环境

    protected final String getProductId() {
        return flow.product().id();
    }

    protected final String getProductName() {
        return flow.product().displayName();
    }

    protected final String getVersion() {
        return flow.product().version();
    }

    /** 集群部署（{@code install.mode: cluster}）。单机部署也可以有多个节点，见 {@link #getNodes()}。 */
    protected final boolean isCluster() {
        return flow.isCluster();
    }

    /** 要安装的节点（{@code install.nodes}）；没有节点页或没有填写时只有本机（{@code local}）。集群没有填写时为空。 */
    protected final List<String> getNodes() {
        return flow.nodes();
    }

    /** 节点列表字段的值（每一项是节点自己写的设置）。 */
    protected final List<Node> getNodeList(String key) {
        return vars().getNodeList(key);
    }

    /** “节点目录”字段的值。 */
    protected final List<NodeDirs> getNodeDirs(String key) {
        return vars().getNodeDirs(key);
    }

    /**
     * 运行安装程序的这台机器的地址，供其他节点访问（节点名 {@code local} 对它们没有意义）：
     * 有其他节点时是连接它们所用的地址，否则是缺省路由所用的地址；没有网络时是 {@code 127.0.0.1}。
     */
    protected final String localAddress() {
        return org.slackerdb.installer.internal.flow.LocalAddress.towards(getNodes());
    }

    /** 某个节点是 Windows：已连接的看实际平台，否则看节点上选择的操作系统。不会触发连接。 */
    protected final boolean isWindows(String node) {
        return flow.isWindows(node);
    }

    /** 安装包里装到 {@code platform}（如 {@code linux-x64}）节点上的文件：相对安装目录的路径。没有安装包时为空。 */
    protected final Set<String> packageFiles(String platform) {
        return flow.runtime().payload().fileSizes(platform).keySet();
    }

    /** 运行安装程序的机器的平台标识，如 {@code linux-x64}。 */
    protected final String localPlatform() {
        return flow.localPlatform().id();
    }

    /**
     * 把安装包里 {@code platform} 平台的部分文件解压到本机的 {@code dir}（保持相对路径），供页面在安装之前使用，
     * 例如用包里的客户端测试连接。
     */
    protected final void extractPackageFiles(String platform, Predicate<String> filter, Path dir) {
        flow.runtime().payload().extract(platform, filter, dir);
    }

    /**
     * 目标机是 Windows：只装本机时看本机；否则要求已连接的节点全部是 Windows（节点还没连接时为 false）。
     * 安装动作里要按节点判断时用 {@link ActionContext#isWindows()}。
     */
    protected final boolean isWindows() {
        return flow.targetsAreWindows();
    }

    /** 终端模式（{@code install.sh -f}），没有界面。 */
    protected final boolean isHeadless() {
        return flow.headless();
    }

    /** 第一台目标机（只装本机时就是本机）。需要时才连接，连接失败抛出异常。 */
    protected final Host host() {
        return flow.hosts().getFirst();
    }

    /** 全部目标机。 */
    protected final List<Host> hosts() {
        return flow.hosts();
    }

    /**
     * 在每台目标机上执行一项检查并汇总：任一台 ERROR 即 ERROR；有其他节点时消息前加节点名。
     * 连接失败也算 ERROR。
     */
    protected final Result onEachHost(Function<Host, Result> check) {
        return flow.onEachHost(check);
    }

    // ================================================================== 交互

    /** 询问是/否。终端模式下：带 {@code --yes} 时为“是”，否则为“否”。 */
    protected final boolean confirm(String message) {
        return flow.interaction().confirm(message);
    }

    /** 在本页显示一条提示。 */
    protected final void info(String message) {
        flow.interaction().message(this, Result.Level.INFO, message);
    }

    protected final void warn(String message) {
        flow.interaction().message(this, Result.Level.WARN, message);
    }

    /** 在本页显示一条错误（通常接着在 onNext 中返回 false）。 */
    protected final void error(String message) {
        flow.interaction().message(this, Result.Level.ERROR, message);
    }

    /** 框架内部使用（默认页面与本类同包）。 */
    final PageFlow flow() {
        return flow;
    }
}
