package org.slackerdb.installer.framework;

/**
 * 产品安装程序的入口：声明产品信息，注册动作、检查、向导等。
 *
 * <pre>
 * public final class DemoInstaller extends InstallerApplication {
 *     public static void main(String[] args) { Installer.launch(new DemoInstaller(), args); }
 *     public ProductInfo product() { ... }
 *     public void register(Registry r) { r.action(new DemoInstallAction()); ... }
 * }
 * </pre>
 *
 * <p>组件清单 {@code components.yaml} 和参数目录 {@code parameters.yaml} 从产品的 classpath 自动加载。</p>
 */
public abstract class InstallerApplication {

    public abstract ProductInfo product();

    public abstract void register(Registry registry);

    /** 组件清单的 classpath 资源名。 */
    public String componentsResource() {
        return "components.yaml";
    }

    /** 参数目录的 classpath 资源名。 */
    public String parametersResource() {
        return "parameters.yaml";
    }

    /** 加载组件清单、参数目录、模板所用的类加载器。 */
    public ClassLoader resourceLoader() {
        return getClass().getClassLoader();
    }
}
