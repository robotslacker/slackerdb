package org.slackerdb.installer.internal.flow;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.Field;
import org.slackerdb.installer.FinishPage;
import org.slackerdb.installer.Host;
import org.slackerdb.installer.InstallPage;
import org.slackerdb.installer.InstallerApp;
import org.slackerdb.installer.InstallerPage;
import org.slackerdb.installer.Language;
import org.slackerdb.installer.Node;
import org.slackerdb.installer.Result;
import org.slackerdb.installer.SummaryPage;
import org.slackerdb.installer.internal.InstallerRuntime;
import org.slackerdb.installer.internal.ProductInfo;
import org.slackerdb.installer.internal.component.ComponentDef;
import org.slackerdb.installer.internal.component.ComponentManifest;
import org.slackerdb.installer.internal.engine.AbortSignal;
import org.slackerdb.installer.internal.engine.ExecutionListener;
import org.slackerdb.installer.internal.engine.Plan;
import org.slackerdb.installer.internal.engine.PlanContext;
import org.slackerdb.installer.internal.engine.RunOptions;
import org.slackerdb.installer.internal.engine.RunReport;
import org.slackerdb.installer.internal.response.DeploymentSpec;
import org.slackerdb.installer.internal.response.EnvRefs;
import org.slackerdb.installer.internal.response.FieldError;
import org.slackerdb.installer.internal.response.Mode;
import org.slackerdb.installer.internal.response.SshSpec;
import org.slackerdb.installer.internal.response.ValidationErrors;
import org.slackerdb.installer.internal.target.Platform;
import org.slackerdb.installer.internal.target.Target;
import org.slackerdb.installer.internal.target.TargetConnector;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 页面流程控制器：页面的创建、顺序、可见性、回退、校验流水线、目标机连接、检查与安装的执行。
 * Web 向导与终端模式共用；不依赖任何界面技术。
 *
 * <p>框架调用页面/动作/检查的代码时，通过 {@link #CURRENT} 把自己放进线程上下文，页面基类在构造时取用。</p>
 */
public final class PageFlow {

    private static final ThreadLocal<PageFlow> CURRENT = new ThreadLocal<>();

    /** 安装变量：部署方式 standalone/cluster。 */
    public static final String MODE = "install.mode";
    public static final String DIR = "install.dir";
    public static final String COMPONENTS = "install.components";
    public static final String NODES = "install.nodes";
    public static final String SSH_USER = "install.ssh.user";
    public static final String SSH_PORT = "install.ssh.port";
    public static final String SSH_KEY = "install.ssh.keyFile";
    public static final String SSH_PASSWORD = "install.ssh.password";
    public static final String SSH_PASSPHRASE = "install.ssh.keyPassphrase";
    public static final String ROLES = "install.roles.";
    public static final String OVERRIDE = "checks.override.";

    private final InstallerApp app;
    private final InstallerRuntime runtime;
    private final VariableStore vars;
    private final boolean headless;
    private volatile Interaction interaction;
    private final List<InstallerPage> pages = new ArrayList<>();
    private final Map<InstallerPage, PageStatus> status = new IdentityHashMap<>();
    private final Deque<Integer> history = new ArrayDeque<>();
    private int current;
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private final HostPool hostPool = new HostPool();

    private volatile RunReport checkReport;
    private volatile String checkSignature;
    private volatile InstallRun install;

    public PageFlow(InstallerApp app, InstallerRuntime runtime, Interaction interaction, boolean headless) {
        this.app = app;
        this.runtime = runtime;
        this.interaction = interaction;
        this.headless = headless;
        this.vars = new VariableStore(runtime.env());
        vars.declarePrefix(ROLES);
        vars.declarePrefix(OVERRIDE);
        vars.onChange(this::changed);
    }

    // ================================================================== 线程上下文

    /** 页面/动作/检查基类在构造时调用。 */
    public static PageFlow current() {
        PageFlow f = CURRENT.get();
        if (f == null) {
            throw new IllegalStateException(I18n.t("flow.notCreatedByFramework"));
        }
        return f;
    }

    /** 在本流程的上下文中执行（页面回调、创建页面/动作都要经过这里）。 */
    public <T> T call(Supplier<T> body) {
        PageFlow old = CURRENT.get();
        CURRENT.set(this);
        try {
            return body.get();
        } finally {
            if (old == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(old);
            }
        }
    }

    public void run(Runnable body) {
        call(() -> {
            body.run();
            return null;
        });
    }

    // ================================================================== 基本信息

    public InstallerApp app() {
        return app;
    }

    public InstallerRuntime runtime() {
        return runtime;
    }

    public ProductInfo product() {
        return runtime.product();
    }

    public VariableStore vars() {
        return vars;
    }

    public boolean headless() {
        return headless;
    }

    public Interaction interaction() {
        return interaction;
    }

    public void interaction(Interaction i) {
        this.interaction = i;
    }

    public boolean isCluster() {
        return "cluster".equals(vars.getString(MODE));
    }

    /** 要安装的节点；单机部署没有节点页时只有本机。 */
    public List<String> nodes() {
        List<String> n = vars.getList(NODES);
        return n.isEmpty() && !isCluster() ? List.of(TargetConnector.LOCAL) : n;
    }

    /**
     * 要安装的节点及设置：节点自己没有写的登录项取 {@code install.ssh.*}（响应文件里全部节点共用的写法），
     * 用户缺省是当前用户，端口缺省 22。程序目录没有写时为 null。引用（{@code ${env:NAME}}）没有展开。
     */
    public List<Node> nodeList() {
        Node shared = new Node("*", null, vars.getInt(SSH_PORT) == null ? Integer.valueOf(22) : vars.getInt(SSH_PORT),
                text(SSH_USER) == null ? System.getProperty("user.name") : text(SSH_USER), text(SSH_PASSWORD), text(SSH_KEY),
                text(SSH_PASSPHRASE), null);
        List<Node> own = vars.getNodeList(NODES);
        if (own.isEmpty() && !isCluster()) {
            own = List.of(Node.of(TargetConnector.LOCAL));
        }
        return own.stream().map(n -> n.orElse(shared)).toList();
    }

    private String text(String key) {
        Object v = vars.raw(key);
        return v == null ? null : String.valueOf(v);
    }

    /** 节点的程序目录（已展开）。 */
    public String installDirOf(String node) {
        for (Node n : nodeList()) {
            if (n.host().equals(node) && n.dir() != null) {
                return vars.resolve(n.dir());
            }
        }
        return vars.getString(DIR);
    }

    /** 把节点各自的登录和程序目录写进部署段。 */
    static void applyNodes(DeploymentSpec d, List<Node> nodes, Function<String, String> resolve) {
        for (Node n : nodes) {
            SshSpec ssh = null;
            if (!n.isLocal()) {
                ssh = new SshSpec();
                ssh.setUser(resolve.apply(n.user()));
                ssh.setPort(n.port() == null ? 22 : n.port());
                ssh.setPrivateKey(resolve.apply(n.keyFile()));
                ssh.setPassword(resolve.apply(n.password()));
                ssh.setPassphrase(resolve.apply(n.keyPassphrase()));
            }
            d.setNode(n.host(), ssh, n.dir() == null ? null : resolve.apply(n.dir()));
        }
    }

    /** 节点是 Windows：已连接的看实际平台，否则看选择的操作系统。 */
    public boolean isWindows(String node) {
        for (Host h : hostPool.peek()) {
            if (h.name().equals(node)) {
                return h.isWindows();
            }
        }
        if (TargetConnector.LOCAL.equals(node)) {
            return runtime.localPlatform().isWindows();
        }
        return nodeList().stream().anyMatch(n -> n.host().equals(node) && n.isWindows());
    }

    /** 只装本机（不需要 SSH）。 */
    public boolean localOnly() {
        return nodes().equals(List.of(TargetConnector.LOCAL));
    }

    public void addListener(Runnable r) {
        listeners.add(r);
    }

    public void removeListener(Runnable r) {
        listeners.remove(r);
    }

    /** 状态有变化（界面据此刷新）。 */
    public void changed() {
        for (Runnable r : listeners) {
            try {
                r.run();
            } catch (RuntimeException ignored) {
                // 已关闭的界面
            }
        }
    }

    // ================================================================== 页面

    /** 创建全部页面并调用 init()，进入第一个可见页面。 */
    public void start() {
        List<InstallerPage> created = createPages();
        synchronized (this) {
            for (InstallerPage p : created) {
                pages.add(p);
                status.put(p, new PageStatus());
            }
        }
        current = nextVisible(-1);
        enter(current);
    }

    /** 按 app 的页面顺序创建页面并执行 init()。 */
    private List<InstallerPage> createPages() {
        return call(() -> {
            List<InstallerPage> list = new ArrayList<>();
            for (Class<? extends InstallerPage> c : app.getPages()) {
                try {
                    list.add(c.getDeclaredConstructor().newInstance());
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(I18n.t("flow.cannotCreatePage", c.getName(), e), e);
                }
            }
            for (InstallerPage p : list) {
                p.init();
            }
            return list;
        });
    }

    /**
     * 切换界面语言：页面重新创建、重新执行 init()（标题、说明、字段标签换成新语言），已填写的值、当前位置、
     * 走过的页面都保留；页面上的校验消息清空。系统检查的结果作废，在检查页上时立即重新检查。
     * 安装过程中已经输出的日志保持原来的语言。
     */
    public void setLanguage(Language language) {
        if (language == I18n.language()) {
            return;
        }
        I18n.setLanguage(language);
        List<InstallerPage> created = createPages();
        synchronized (this) {
            pages.clear();
            status.clear();
            for (InstallerPage p : created) {
                pages.add(p);
                status.put(p, new PageStatus());
            }
            checkReport = null;
            checkSignature = null;
        }
        InstallerPage p = currentPage();
        if (!(p instanceof InstallPage)) {
            enter(current);
        } else {
            changed();
        }
    }

    public List<InstallerPage> pages() {
        return List.copyOf(pages);
    }

    public synchronized int currentIndex() {
        return current;
    }

    public synchronized InstallerPage currentPage() {
        return pages.get(current);
    }

    public PageStatus status(InstallerPage p) {
        return status.get(p);
    }

    public boolean isVisible(InstallerPage p) {
        return call(() -> {
            try {
                return p.isVisible();
            } catch (RuntimeException e) {
                return true;
            }
        });
    }

    public List<InstallerPage> visiblePages() {
        return pages.stream().filter(this::isVisible).toList();
    }

    /** 已经走过（可以点击回去）的页面。 */
    public synchronized boolean visited(int index) {
        return history.contains(index);
    }

    @SuppressWarnings("unchecked")
    public <P extends InstallerPage> P page(Class<P> type) {
        for (InstallerPage p : pages) {
            if (type.isInstance(p)) {
                return (P) p;
            }
        }
        return null;
    }

    private int nextVisible(int from) {
        for (int i = from + 1; i < pages.size(); i++) {
            if (isVisible(pages.get(i))) {
                return i;
            }
        }
        return Math.max(0, Math.min(from, pages.size() - 1));
    }

    private void enter(int index) {
        InstallerPage p = pages.get(index);
        run(() -> {
            try {
                p.onEnter();
            } catch (RuntimeException e) {
                status(p).message(Result.error(I18n.t("flow.enterError", rootMessage(e))));
            }
        });
        changed();
    }

    // ================================================================== 翻页

    /**
     * 点“下一步”：校验流水线（字段 → validate → 默认页检查 → 警告确认 → onNext），通过后进入下一个可见页面。
     *
     * @return 是否已翻页
     */
    public boolean next() {
        int index;
        synchronized (this) {
            index = current;
        }
        InstallerPage page = pages.get(index);
        if (!passes(page, true)) {
            changed();
            return false;
        }
        int target = nextVisible(index);
        if (target == index) {
            return false;
        }
        synchronized (this) {
            history.push(index);
            current = target;
        }
        status(pages.get(target)).clear();
        enter(target);
        return true;
    }

    /** 点“上一步”。 */
    public boolean prev() {
        InstallerPage page = currentPage();
        boolean ok = call(() -> {
            try {
                return page.onPrev();
            } catch (RuntimeException e) {
                status(page).message(Result.error(rootMessage(e)));
                return false;
            }
        });
        if (!ok) {
            changed();
            return false;
        }
        synchronized (this) {
            if (history.isEmpty()) {
                return false;
            }
            current = history.pop();
        }
        status(currentPage()).clear();
        enter(current);
        return true;
    }

    /** 跳回某个已经走过的页面。 */
    public boolean back(int index) {
        synchronized (this) {
            if (!history.contains(index)) {
                return false;
            }
            while (!history.isEmpty() && history.peek() != index) {
                history.pop();
            }
            current = history.pop();
        }
        status(currentPage()).clear();
        enter(current);
        return true;
    }

    public boolean cancel() {
        InstallerPage page = currentPage();
        return call(() -> {
            try {
                return page.onCancel();
            } catch (RuntimeException e) {
                return true;
            }
        });
    }

    /**
     * 一页的校验流水线。
     *
     * @param interactive 是否对警告询问；加载响应文件后的“快进”中，警告只留在页面上、不阻断，
     *                    有 confirmation() 时停在那一页。两种情况都调用 onNext，结果与逐页点“下一步”相同
     */
    public boolean passes(InstallerPage page, boolean interactive) {
        PageStatus st = status(page);
        st.clear();
        List<Result> problems = evaluate(page);
        List<Result> errors = problems.stream().filter(Result::isError).toList();
        List<Result> warnings = problems.stream().filter(Result::isWarn).toList();
        for (Result r : problems) {
            boolean onPage = page.getFields().stream()
                    .anyMatch(f -> f.isValue() && f.getKey().equals(r.key()) && f.isVisible(vars));
            if (onPage && r.isError()) {
                st.fieldError(r.key(), r.message());
            } else {
                st.message(r);
            }
        }
        if (!errors.isEmpty()) {
            return false;
        }
        if (!warnings.isEmpty() && interactive) {
            StringBuilder sb = new StringBuilder(I18n.t("flow.warnHeader"));
            warnings.forEach(w -> sb.append("  · ").append(w.message()).append('\n'));
            sb.append(I18n.t("flow.continueAnyway"));
            if (!interaction.confirm(sb.toString())) {
                return false;
            }
        }
        String question;
        try {
            question = call(page::confirmation);
        } catch (RuntimeException e) {
            st.message(Result.error(rootMessage(e)));
            return false;
        }
        if (question != null) {
            if (!interactive) {
                st.message(Result.warn(question));
                return false;
            }
            if (!interaction.confirm(question)) {
                return false;
            }
        }
        return call(() -> {
            try {
                return page.onNext();
            } catch (RuntimeException e) {
                st.message(Result.error(rootMessage(e)));
                return false;
            }
        });
    }

    /** 字段校验 → validate() → 默认页面检查；返回全部非 OK 结果。 */
    public List<Result> evaluate(InstallerPage page) {
        List<Result> out = new ArrayList<>();
        for (Field f : page.getFields()) {
            if (f.isValue() && f.isVisible(vars)) {
                FieldError e = vars.validate(f);
                if (e != null) {
                    out.add(Result.error(f.getKey(), e.message()));
                } else if (f.getType() == Field.Type.NODE_DIRS) {
                    List<String> unknown = vars.getList(f.getKey()).stream().filter(h -> !nodes().contains(h)).toList();
                    if (!unknown.isEmpty()) {
                        out.add(Result.error(f.getKey(), I18n.t("nodeDirs.unknownNode", String.join(", ", unknown), String.join(", ", nodes()))));
                    }
                }
            }
        }
        if (!out.isEmpty()) {
            return out;
        }
        run(() -> {
            try {
                Result r = page.validate();
                if (r != null && !r.isOk()) {
                    out.add(r);
                }
            } catch (RuntimeException e) {
                out.add(Result.error(I18n.t("flow.validateError", rootMessage(e))));
            }
            if (out.stream().anyMatch(Result::isError)) {
                return;
            }
            try {
                for (Result r : page.frameworkChecks()) {
                    if (r != null && !r.isOk()) {
                        out.add(r);
                    }
                }
            } catch (RuntimeException e) {
                out.add(Result.error(rootMessage(e)));
            }
        });
        return out;
    }

    // ================================================================== 响应文件

    /** 加载响应文件（可以不完整），然后从当前页面开始快进到第一个有问题的页面。 */
    public ValidationErrors load(String text) {
        ValidationErrors errors = ResponseFiles.load(text, vars, product());
        boolean unusable = errors.all().stream()
                .anyMatch(e -> e.path().isEmpty() || e.path().equals(ResponseFiles.PRODUCT));
        if (!unusable) {
            fastForward();
        }
        return errors;
    }

    /** 快进：依次检查后面的页面，停在第一个有问题的页面；最远到摘要页。 */
    public void fastForward() {
        while (true) {
            InstallerPage p = currentPage();
            if (p instanceof SummaryPage || p instanceof InstallPage || p instanceof FinishPage) {
                break;
            }
            if (!passes(p, false)) {
                break;
            }
            int target = nextVisible(current);
            if (target == current) {
                break;
            }
            synchronized (this) {
                history.push(current);
                current = target;
            }
            enter(current);
        }
        changed();
    }

    /** 当前内容的响应文件文本。 */
    public String responseFile(ResponseFiles.Mode mode) {
        return ResponseFiles.write(vars, product(), mode, this::included, mode == ResponseFiles.Mode.SAVE ? missingCount() : 0);
    }

    /** 字段是否属于本次配置：所在页面可见、字段本身可见。 */
    public boolean included(Field f) {
        for (InstallerPage p : pages) {
            if (p.getFields().contains(f)) {
                return isVisible(p) && f.isVisible(vars);
            }
        }
        return true;
    }

    public int missingCount() {
        int n = 0;
        for (Field f : vars.defs()) {
            if (included(f)) {
                FieldError e = vars.validate(f);
                if (e != null && e.kind() == FieldError.Kind.MISSING) {
                    n++;
                }
            }
        }
        return n;
    }

    // ================================================================== 目标机

    /** 目标机（按当前的部署设置连接，设置变化时重连）。 */
    /** 只装本机：本机是 Windows；否则：已连接的节点全部是 Windows（还没连接时为 false，不会触发连接）。 */
    public boolean targetsAreWindows() {
        if (localOnly()) {
            return runtime.localPlatform().isWindows();
        }
        List<Host> connected = hostPool.peek();
        return !connected.isEmpty() && connected.stream().allMatch(Host::isWindows);
    }

    public List<Host> hosts() {
        return hostPool.get(this);
    }

    public Result onEachHost(Function<Host, Result> check) {
        List<Host> hs;
        try {
            hs = hosts();
        } catch (RuntimeException e) {
            return Result.error(rootMessage(e));
        }
        List<Result> results = hs.parallelStream().map(h -> call(() -> {
            try {
                Result r = check.apply(h);
                return r == null ? Result.ok() : r;
            } catch (RuntimeException e) {
                return Result.error(rootMessage(e));
            }
        })).toList();
        Result worst = Result.ok();
        StringBuilder sb = new StringBuilder();
        String key = null;
        for (int i = 0; i < hs.size(); i++) {
            Result r = results.get(i);
            if (r.message() == null) {
                continue;
            }
            if (r.level().ordinal() > worst.level().ordinal()) {
                worst = r;
            }
            if (key == null) {
                key = r.key();
            }
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            sb.append(!localOnly() ? I18n.t("common.keyPrefix", hs.get(i).name()) : "").append(r.message());
        }
        if (worst.message() == null) {
            return Result.ok();
        }
        return switch (worst.level()) {
            case ERROR -> key == null ? Result.error(sb.toString()) : Result.error(key, sb.toString());
            case WARN -> Result.warn(sb.toString());
            default -> Result.info(sb.toString());
        };
    }

    /** 断开所有目标机。 */
    public void close() {
        hostPool.close();
        InstallRun r = install;
        if (r != null) {
            r.abort.request();
        }
    }

    // ================================================================== 部署模型

    /** 由安装变量换算出引擎使用的模型。 */
    public VarSpec spec() {
        Map<String, Object> tv = new LinkedHashMap<>();
        for (Field f : vars.defs()) {
            if (!included(f)) {
                continue;
            }
            Object v = vars.raw(f.getKey());
            if (v instanceof String s && EnvRefs.isRef(s)) {
                v = vars.getString(f.getKey());
            }
            if (v != null) {
                tv.put(f.getKey(), v instanceof List<?> l ? String.join(",", l.stream().map(String::valueOf).toList()) : v);
            }
        }
        VarSpec spec = new VarSpec(vars, tv);
        spec.setApiVersion(product().apiVersion());
        spec.setAction("install");
        DeploymentSpec d = spec.getDeployment();
        d.setMode(localOnly() ? Mode.LOCAL : Mode.CLUSTER);
        d.setInstallDir(vars.getString(DIR));
        applyNodes(d, nodeList(), vars::resolve);
        if (!localOnly()) {
            d.setNodes(targetNodes());
            Map<String, List<String>> roles = new LinkedHashMap<>();
            vars.getMap(ROLES).forEach((node, v) -> roles.put(node, VariableStore.splitList(
                    v instanceof List<?> l ? String.join(",", l.stream().map(String::valueOf).toList()) : String.valueOf(v))));
            d.setRoles(roles);
            String platform = null;
            try {
                List<String> platforms = hosts().stream().map(Host::platform).distinct().toList();
                org.slackerdb.installer.NodesPage np = page(org.slackerdb.installer.NodesPage.class);
                boolean mixedAllowed = np != null && !np.isRequireSamePlatform();
                // 产品允许混合平台且节点平台确实不同：不设统一平台，每个节点按自己的平台检查、取 payload、过滤组件
                platform = mixedAllowed && platforms.size() > 1 ? null : platforms.getFirst();
            } catch (RuntimeException ignored) {
                // 连接失败由引擎在连接阶段报告
            }
            d.setPlatform(platform);
        } else {
            d.setPlatform(runtime.localPlatform().id());
        }
        d.getOptions().setParallelism(runtime.parallelism());
        d.setComponents(new ArrayList<>(selectedComponents(d.getPlatform())));
        Map<String, String> overrides = new LinkedHashMap<>();
        vars.getMap(OVERRIDE).forEach((k, v) -> overrides.put(k, String.valueOf(v)));
        spec.getChecks().setOverride(overrides);
        return spec;
    }

    /**
     * 有多个节点时本次执行的节点：安装页 {@link InstallPage#getTargetNodes()} 给出的子集（保持 install.nodes 的顺序），
     * 没有给出时为全部节点。不在 install.nodes 中的节点直接报错，避免在未连接检查过的机器上执行。
     */
    public List<String> targetNodes() {
        List<String> all = new ArrayList<>(nodes());
        InstallPage ip = page(InstallPage.class);
        if (ip == null) {
            return all;
        }
        List<String> chosen = call(ip::getTargetNodes);
        if (chosen == null) {
            return all;
        }
        for (String n : chosen) {
            if (!all.contains(n)) {
                throw new IllegalStateException(I18n.t("flow.targetNotInNodes", n, String.join(", ", all)));
            }
        }
        List<String> out = new ArrayList<>();
        for (String n : all) {
            if (chosen.contains(n)) {
                out.add(n);
            }
        }
        if (out.isEmpty()) {
            throw new IllegalStateException(I18n.t("flow.noTargetNodes"));
        }
        return out;
    }

    private volatile boolean responseChanged;

    /** 产品声明：本次执行改变了部署，保存的响应文件需要更新（终端模式写出 {@code <原名>.new.yaml}）。 */
    public void markResponseChanged() {
        responseChanged = true;
        changed();
    }

    public boolean isResponseChanged() {
        return responseChanged;
    }

    /** 本次是否安装/更新程序（{@link InstallPage#isProgramInstall()}）。 */
    public boolean isProgramInstall() {
        InstallPage ip = page(InstallPage.class);
        return ip == null || Boolean.TRUE.equals(call(ip::isProgramInstall));
    }

    /** 可见页面上可见的数据目录字段（{@code .dataDirectory()}）的值。 */
    public List<String> dataDirectories() {
        return dataDirectories(null);
    }

    /** 其中用于某个节点的（见 {@link Field#onlyOnNodes}）；{@code node} 为 null 时是全部。 */
    public List<String> dataDirectories(String node) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (InstallerPage p : pages) {
            if (!isVisible(p)) {
                continue;
            }
            for (Field f : p.getFields()) {
                if (f.isDataDirectory() && f.isVisible(vars) && (node == null || f.appliesTo(node))) {
                    String v = vars.getString(f.getKey());
                    if (v != null && !v.isBlank()) {
                        out.add(v);
                    }
                }
            }
        }
        return new ArrayList<>(out);
    }

    /** 本次要安装的组件：组件页的选择 → 安装类型页的预设 → 清单中的全部组件。 */
    public List<String> selectedComponents(String platform) {
        org.slackerdb.installer.ComponentsPage cp = page(org.slackerdb.installer.ComponentsPage.class);
        if (cp != null && isVisible(cp)) {
            return vars.getList(COMPONENTS);
        }
        org.slackerdb.installer.InstallTypePage tp = page(org.slackerdb.installer.InstallTypePage.class);
        if (tp != null && isVisible(tp)) {
            List<String> preset = tp.getSelectedComponents();
            if (preset != null) {
                return new ArrayList<>(runtime.components().closure(preset, platform));
            }
        }
        return defaultComponents(platform);
    }

    /** 没有组件页时的组件：清单中全部适用于该平台的组件。 */
    public List<String> defaultComponents(String platform) {
        ComponentManifest m = runtime.components();
        if (m.isEmpty()) {
            return List.of();
        }
        List<String> all = new ArrayList<>();
        for (ComponentDef c : m.components()) {
            if (!c.isGroup() && (platform == null || c.appliesTo(platform))) {
                all.add(c.getId());
            }
        }
        return new ArrayList<>(m.closure(all, platform));
    }

    public PagesAction action() {
        return new PagesAction(this);
    }

    /** 执行计划（摘要页与预演使用）。 */
    public Map<String, List<String>> planDescription() {
        VarSpec spec = spec();
        return call(() -> {
            Plan plan = runtime.engine().plan(action(), spec);
            return plan.describe(new PlanContext(runtime, spec));
        });
    }

    // ================================================================== 安装前检查

    /** 执行安装前检查（不做任何改动）。 */
    public RunReport runChecks() {
        String sig = responseFile(ResponseFiles.Mode.PREVIEW);
        VarSpec spec = spec();
        RunReport r = call(() -> runtime.engine().run(action(), spec, RunOptions.builder().dryRun(true).build()));
        checkReport = r;
        checkSignature = sig;
        changed();
        return r;
    }

    /** 最近一次检查结果；配置改变后返回 null。 */
    public RunReport checkReport() {
        RunReport r = checkReport;
        if (r == null || !responseFile(ResponseFiles.Mode.PREVIEW).equals(checkSignature)) {
            return null;
        }
        return r;
    }

    // ================================================================== 安装

    /** 一次安装执行的状态（Web 进度页读取）。 */
    public static final class InstallRun {
        private static final int MAX_LOG = 2000;
        final AbortSignal abort = new AbortSignal();
        private final Deque<String> log = new ArrayDeque<>();
        volatile RunReport report;
        volatile boolean finished;

        public RunReport report() {
            return report;
        }

        public boolean finished() {
            return finished;
        }

        public boolean succeeded() {
            return finished && report != null && report.exitCode() == RunReport.OK;
        }

        public void abort() {
            abort.request();
        }

        public boolean abortRequested() {
            return abort.requested();
        }

        public List<String> log() {
            synchronized (log) {
                return List.copyOf(log);
            }
        }

        void append(String line) {
            synchronized (log) {
                log.addLast(line);
                while (log.size() > MAX_LOG) {
                    log.removeFirst();
                }
            }
        }
    }

    public InstallRun install() {
        return install;
    }

    private volatile InstallRun uninstall;

    /** 最近一次（Web 卸载页发起的）卸载；没有时为 null。 */
    public InstallRun uninstallRun() {
        return uninstall;
    }

    /**
     * 开始卸载（Web 卸载页）：与安装共用进度与日志的展示方式。Web 模式在后台线程执行并立即返回；终端模式同步执行。
     * 安装或另一次卸载正在执行时不启动，返回正在执行的那一次。
     */
    public synchronized InstallRun startUninstall(org.slackerdb.installer.internal.engine.UninstallSpec spec,
                                                  boolean dryRun) {
        if (install != null && !install.finished) {
            return install;
        }
        if (uninstall != null && !uninstall.finished) {
            return uninstall;
        }
        InstallRun run = new InstallRun();
        uninstall = run;
        Runnable body = () -> {
            try {
                RunOptions options = RunOptions.builder().dryRun(dryRun).abort(run.abort)
                        .listener(new LogCollector(run, this::changed)).build();
                run.report = runtime.engine().run(new org.slackerdb.installer.internal.engine.UninstallAction(),
                        spec, options);
            } catch (RuntimeException e) {
                run.append(I18n.t("flow.execError", rootMessage(e)));
            } finally {
                run.finished = true;
                changed();
            }
        };
        if (headless) {
            body.run();
        } else {
            Thread t = new Thread(body, "installer-uninstall");
            t.setDaemon(true);
            t.start();
        }
        return run;
    }

    /** 清掉最近一次卸载的结果（回到安装向导时）。正在执行时不清。 */
    public synchronized void clearUninstall() {
        if (uninstall != null && uninstall.finished) {
            uninstall = null;
        }
    }

    /**
     * 开始安装。Web 模式在后台线程执行并立即返回；终端模式同步执行。
     *
     * @param extra 额外的执行监听（终端输出）
     */
    public synchronized InstallRun startInstall(boolean dryRun, String failAt, ExecutionListener extra) {
        if (install != null && !install.finished) {
            return install;
        }
        InstallRun run = new InstallRun();
        install = run;
        responseChanged = false;
        Runnable body = () -> {
            try {
                VarSpec spec = spec();
                RunOptions.Builder b = RunOptions.builder().dryRun(dryRun).abort(run.abort).failAt(failAt)
                        .listener(new LogCollector(run, this::changed));
                if (extra != null) {
                    b.listener(extra);
                }
                run.report = call(() -> runtime.engine().run(action(), spec, b.build()));
            } catch (RuntimeException e) {
                run.append(I18n.t("flow.execError", rootMessage(e)));
            } finally {
                run.finished = true;
                changed();
            }
        };
        if (headless) {
            body.run();
        } else {
            Thread t = new Thread(body, "installer-run");
            t.setDaemon(true);
            t.start();
        }
        return run;
    }

    /** 把执行事件收进进度日志。 */
    private static final class LogCollector implements ExecutionListener {
        private final InstallRun run;
        private final Runnable changed;
        private final java.time.format.DateTimeFormatter time = java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss");

        LogCollector(InstallRun run, Runnable changed) {
            this.run = run;
            this.changed = changed;
        }

        private void add(String node, String level, String line) {
            run.append(java.time.LocalTime.now().format(time) + " " + ("*".equals(node) ? "" : "[" + node + "] ")
                    + ("INFO".equals(level) ? "" : level + " ") + line);
            changed.run();
        }

        @Override
        public void runStarted(RunReport r) {
            run.report = r;
            changed.run();
        }

        @Override
        public void phase(org.slackerdb.installer.internal.engine.RunPhase phase) {
            add("*", "INFO", "== " + phase.label());
        }

        @Override
        public void nodeConnectFailed(String node, String error) {
            add(node, "ERROR", I18n.t("common.connectFailed", error));
        }

        @Override
        public void checkOutcome(org.slackerdb.installer.internal.check.CheckOutcome o) {
            if (o.notable()) {
                add(o.node(), o.blocking() ? "ERROR" : o.severity() == org.slackerdb.installer.internal.check.Severity.INFO ? "INFO" : "WARN", I18n.t("common.kv", o.description(), o.result().actual()));
            }
        }

        @Override
        public void log(String node, Level level, String line) {
            add(node, level.name(), line);
        }

        @Override
        public void stepFinished(String node, int index, int total, String description, boolean ok,
                                 java.time.Duration elapsed) {
            changed.run();
        }

        @Override
        public void nodeFinished(org.slackerdb.installer.internal.engine.NodeReport node) {
            changed.run();
        }
    }

    // ================================================================== 工具

    public static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        String m = t.getMessage();
        if (m == null || m.isBlank()) {
            m = e.getMessage();
        }
        return m == null ? t.getClass().getSimpleName() : m;
    }

    /** 按部署设置连接目标机，设置不变时复用连接。 */
    private static final class HostPool {
        private String signature;
        private List<Host> hosts = List.of();
        private String platform;

        synchronized List<Host> get(PageFlow flow) {
            String sig = !flow.localOnly()
                    ? "nodes|" + String.join("|", flow.nodeList().stream().map(n -> String.join(",", n.host(),
                            String.valueOf(n.os()), String.valueOf(n.port()), String.valueOf(n.user()), String.valueOf(n.keyFile()),
                            String.valueOf(java.util.Objects.hash(n.password(), n.keyPassphrase())))).toList())
                    : "local";
            if (sig.equals(signature) && !hosts.isEmpty()) {
                return hosts;
            }
            close();
            DeploymentSpec d = new DeploymentSpec();
            List<String> nodes;
            if (!flow.localOnly()) {
                d.setMode(Mode.CLUSTER);
                applyNodes(d, flow.nodeList(), flow.vars::resolve);
                nodes = flow.nodes();
                if (nodes.isEmpty()) {
                    throw new IllegalStateException(I18n.t("flow.noNodes"));
                }
            } else {
                d.setMode(Mode.LOCAL);
                d.setPlatform(flow.runtime.localPlatform().id());
                nodes = List.of(TargetConnector.LOCAL);
            }
            Map<String, Object> results = new LinkedHashMap<>();
            nodes.parallelStream().forEach(n -> {
                Object r;
                try {
                    r = flow.runtime.connector().connect(n, d);
                } catch (RuntimeException e) {
                    r = e;
                }
                synchronized (results) {
                    results.put(n, r);
                }
            });
            List<Host> ok = new ArrayList<>();
            List<String> failures = new ArrayList<>();
            Map<String, String> chosenOs = new java.util.HashMap<>();
            flow.nodeList().forEach(n -> chosenOs.put(n.host(), n.os()));
            for (String n : nodes) {
                Object r = results.get(n);
                if (r instanceof Target t) {
                    ok.add(new HostImpl(t, () -> flow.installDirOf(n)));
                    String os = chosenOs.get(n);
                    if (os != null && Node.WINDOWS.equals(os) != t.platform().isWindows()) {
                        failures.add(I18n.t("common.kv", n, I18n.t("node.osMismatch", I18n.t("node.os." + os), t.platform().id())));
                    }
                } else {
                    failures.add(I18n.t("common.kv", n, rootMessage((Throwable) r)));
                }
            }
            if (!failures.isEmpty()) {
                ok.forEach(h -> ((HostImpl) h).target().close());
                throw new IllegalStateException(I18n.t("flow.cannotConnect", String.join("\n", failures)));
            }
            hosts = List.copyOf(ok);
            signature = sig;
            platform = hosts.getFirst().platform();
            return hosts;
        }

        synchronized List<Host> peek() {
            return hosts;
        }

        synchronized String connectedPlatform() {
            return platform;
        }

        synchronized void close() {
            for (Host h : hosts) {
                try {
                    ((HostImpl) h).target().close();
                } catch (RuntimeException ignored) {
                    // 关闭失败不影响
                }
            }
            hosts = List.of();
            signature = null;
        }
    }

    /** 本机平台。 */
    public Platform localPlatform() {
        return runtime.localPlatform();
    }
}
