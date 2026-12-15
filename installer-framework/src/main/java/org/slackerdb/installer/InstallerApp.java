package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.Launcher;

import java.util.ArrayList;
import java.util.List;

/**
 * 安装程序的入口。产品写一个子类：声明产品信息，按顺序添加页面。
 *
 * <pre>
 * public class DemoInstaller extends InstallerApp {
 *     public static void main(String[] args) { launch(DemoInstaller.class, args); }
 *
 *     public void configure() {
 *         setProductId("demo");
 *         setProductName("Demo Server");
 *         setVersion("1.0.0");
 *
 *         addWelcomePage(WelcomePage.class);                   // 不需要定制就直接用默认类
 *         addSelectSoftwareTargetPage(DemoTargetPage.class);   // 需要定制就继承默认类
 *         addPage(DemoSettingsPage.class);                     // 自定义页（extends FormPage）
 *         addSystemCheckPage(DemoCheckPage.class);
 *         addSummaryPage(SummaryPage.class);
 *         addInstallPage(DemoInstallPage.class);
 *         addFinishPage(FinishPage.class);
 *     }
 * }
 * </pre>
 *
 * <p>页面顺序 = 调用顺序。必须有 {@link InstallPage} 和 {@link FinishPage}，且分别是倒数第二页和最后一页。
 * 没有添加的页面就不会出现。</p>
 *
 * <p>{@code launch} 根据命令行参数自动选择：Web 向导（默认）、终端安装（{@code -f 响应文件}）、
 * 输出响应文件样例（{@code --print-sample}）、帮助、版本。</p>
 */
public abstract class InstallerApp {

    private String productId;
    private String productName;
    private String version;
    private String responseFileVersion = "1";
    private String componentsResource = "components.yaml";
    private Language defaultLanguage;
    private String messageBundle = DEFAULT_MESSAGE_BUNDLE;

    /** 产品消息文件的缺省基础名：classpath 上的 {@code i18n/messages.properties}（中文）和 {@code i18n/messages_en.properties}（英文）。 */
    public static final String DEFAULT_MESSAGE_BUNDLE = "i18n/messages";
    private final List<Class<? extends InstallerPage>> pages = new ArrayList<>();

    /** 声明产品信息和页面。由框架调用一次。 */
    public abstract void configure();

    /** 启动安装程序（main 中调用）。 */
    public static void launch(Class<? extends InstallerApp> appClass, String[] args) {
        Launcher.launch(create(appClass), args);
    }

    /** 与 {@link #launch} 相同，但返回退出码而不结束 JVM（测试用）。 */
    public static int run(Class<? extends InstallerApp> appClass, String[] args) {
        return Launcher.run(create(appClass), args);
    }

    /** 创建并配置（框架与测试工具使用）。 */
    public static InstallerApp create(Class<? extends InstallerApp> appClass) {
        InstallerApp app;
        try {
            app = appClass.getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(I18n.t("app.cannotCreate", appClass.getName(), e), e);
        }
        I18n.addBundle(DEFAULT_MESSAGE_BUNDLE, appClass.getClassLoader());
        app.configure();
        app.check();
        return app;
    }

    private void check() {
        List<String> problems = new ArrayList<>();
        if (productId == null || !productId.matches("[a-z0-9][a-z0-9_.-]*")) {
            problems.add(I18n.t("app.badProductId", productId));
        }
        if (version == null) {
            problems.add(I18n.t("app.noVersion"));
        }
        int install = indexOf(InstallPage.class);
        int finish = indexOf(FinishPage.class);
        if (install < 0 || finish < 0) {
            problems.add(I18n.t("app.needInstallFinish"));
        } else if (finish != pages.size() - 1 || install != pages.size() - 2) {
            problems.add(I18n.t("app.installFinishLast"));
        }
        for (Class<? extends InstallerPage> single : List.of(WelcomePage.class, LicensePage.class,
                DeploymentModePage.class, NodesPage.class, SelectSoftwareTargetPage.class, InstallTypePage.class,
                ComponentsPage.class, DataDirectoryPage.class, AdminAccountPage.class, ServiceOptionsPage.class,
                SystemCheckPage.class, SummaryPage.class, InstallPage.class, FinishPage.class)) {
            if (pages.stream().filter(single::isAssignableFrom).count() > 1) {
                problems.add(I18n.t("app.onlyOnce", single.getSimpleName()));
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException(I18n.t("app.badConfig", getClass().getSimpleName(), String.join("\n  ", problems)));
        }
    }

    private int indexOf(Class<?> type) {
        for (int i = 0; i < pages.size(); i++) {
            if (type.isAssignableFrom(pages.get(i))) {
                return i;
            }
        }
        return -1;
    }

    // ------------------------------------------------------------------ 产品信息

    /** 产品 id（小写），用于默认目录名、服务名前缀、响应文件中的 {@code product}。 */
    protected final void setProductId(String id) {
        this.productId = id;
    }

    protected final void setProductName(String name) {
        this.productName = name;
    }

    protected final void setVersion(String version) {
        this.version = version;
    }

    /** 响应文件格式版本（字段有不兼容变化时提升）。 */
    protected final void setResponseFileVersion(String v) {
        this.responseFileVersion = v;
    }

    /** 组件清单的 classpath 资源名，默认 {@code components.yaml}；没有该资源表示没有可选组件。 */
    /**
     * 产品消息文件的基础名（classpath 路径，不带语言后缀和 .properties），缺省 {@code i18n/messages}。
     * 文件为 UTF-8：{@code <基础名>.properties} 是中文，{@code <基础名>_en.properties} 是英文。
     */
    protected final void setMessageBundle(String baseName) {
        this.messageBundle = baseName;
        I18n.addBundle(baseName, getClass().getClassLoader());
    }

    /**
     * 缺省界面语言。不设置时按命令行 {@code --lang}、系统语言（LANG）决定；用户在 Web 向导右上角可以随时切换。
     */
    protected final void setDefaultLanguage(Language language) {
        this.defaultLanguage = language;
    }

    /** 取消息资源（见 {@link Messages}）。 */
    protected final String msg(String key, Object... args) {
        return I18n.t(key, args);
    }

    protected final void setComponentsResource(String resource) {
        this.componentsResource = resource;
    }

    // ------------------------------------------------------------------ 页面

    protected final void addWelcomePage(Class<? extends WelcomePage> page) {
        pages.add(page);
    }

    protected final void addLicensePage(Class<? extends LicensePage> page) {
        pages.add(page);
    }

    protected final void addReadmePage(Class<? extends ReadmePage> page) {
        pages.add(page);
    }

    protected final void addDeploymentModePage(Class<? extends DeploymentModePage> page) {
        pages.add(page);
    }

    protected final void addNodesPage(Class<? extends NodesPage> page) {
        pages.add(page);
    }

    protected final void addSelectSoftwareTargetPage(Class<? extends SelectSoftwareTargetPage> page) {
        pages.add(page);
    }

    protected final void addInstallTypePage(Class<? extends InstallTypePage> page) {
        pages.add(page);
    }

    protected final void addComponentsPage(Class<? extends ComponentsPage> page) {
        pages.add(page);
    }

    protected final void addDataDirectoryPage(Class<? extends DataDirectoryPage> page) {
        pages.add(page);
    }

    protected final void addAdminAccountPage(Class<? extends AdminAccountPage> page) {
        pages.add(page);
    }

    protected final void addServiceOptionsPage(Class<? extends ServiceOptionsPage> page) {
        pages.add(page);
    }

    protected final void addSystemCheckPage(Class<? extends SystemCheckPage> page) {
        pages.add(page);
    }

    protected final void addSummaryPage(Class<? extends SummaryPage> page) {
        pages.add(page);
    }

    protected final void addInstallPage(Class<? extends InstallPage> page) {
        pages.add(page);
    }

    protected final void addFinishPage(Class<? extends FinishPage> page) {
        pages.add(page);
    }

    /** 自定义页面（通常继承 {@link FormPage}）。 */
    protected final void addPage(Class<? extends InstallerPage> page) {
        pages.add(page);
    }

    // ------------------------------------------------------------------ 读取（框架使用）

    public final String getProductId() {
        return productId;
    }

    /** 产品显示名：产品消息文件里有 {@code product.name} 时用它（随界面语言变化），否则用 setProductName 的值。 */
    public final String getProductName() {
        if (I18n.has(I18n.PRODUCT_NAME)) {
            return I18n.t(I18n.PRODUCT_NAME);
        }
        return productName == null ? productId : productName;
    }

    /** 缺省语言（没有调用 setDefaultLanguage 时为 null：按系统语言）。 */
    public final Language getDefaultLanguage() {
        return defaultLanguage;
    }

    public final String getMessageBundle() {
        return messageBundle;
    }

    public final String getVersion() {
        return version;
    }

    public final String getResponseFileVersion() {
        return responseFileVersion;
    }

    public final String getComponentsResource() {
        return componentsResource;
    }

    public final List<Class<? extends InstallerPage>> getPages() {
        return List.copyOf(pages);
    }
}
