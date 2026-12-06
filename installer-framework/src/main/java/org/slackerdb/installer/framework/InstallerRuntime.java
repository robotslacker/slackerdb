package org.slackerdb.installer.framework;

import org.slackerdb.installer.framework.component.ComponentManifest;
import org.slackerdb.installer.framework.config.ParameterCatalog;
import org.slackerdb.installer.framework.engine.Action;
import org.slackerdb.installer.framework.engine.Engine;
import org.slackerdb.installer.framework.payload.PayloadStore;
import org.slackerdb.installer.framework.response.ActionSpec;
import org.slackerdb.installer.framework.response.ResponseFileLoader;
import org.slackerdb.installer.framework.response.YamlBinder;
import org.slackerdb.installer.framework.target.TargetConnector;

import java.nio.file.Path;
import java.util.Map;
import java.util.function.Function;

/**
 * 一次安装器进程的运行环境：产品、注册表、组件清单、参数目录、安装包 payload、环境变量、节点连接方式。
 * 终端和 Web 共用同一个实例。
 */
public final class InstallerRuntime {

    private final InstallerApplication app;
    private final ProductInfo product;
    private final Registry registry;
    private final ComponentManifest components;
    private final ParameterCatalog parameters;
    private final PayloadStore payload;
    private final Path logsDir;
    private final Function<String, String> env;
    private final TargetConnector connector;

    private InstallerRuntime(Builder b) {
        this.app = b.app;
        this.product = b.app.product();
        this.registry = new Registry();
        b.app.register(registry);
        this.components = ComponentManifest.load(b.app.resourceLoader(), b.app.componentsResource());
        this.parameters = ParameterCatalog.load(b.app.resourceLoader(), b.app.parametersResource());
        this.payload = b.packageHome == null ? PayloadStore.none() : new PayloadStore(b.packageHome);
        this.logsDir = b.logsDir != null ? b.logsDir
                : (b.packageHome != null ? b.packageHome.resolve("logs") : Path.of("logs"));
        this.env = b.env;
        this.connector = b.connector;
    }

    public static Builder builder(InstallerApplication app) {
        return new Builder(app);
    }

    public static final class Builder {
        private final InstallerApplication app;
        private Path packageHome;
        private Path logsDir;
        private Function<String, String> env = System::getenv;
        private TargetConnector connector = TargetConnector.standard();

        private Builder(InstallerApplication app) {
            this.app = app;
        }

        /** 安装包解压目录（含 payload/、SHA256SUMS）；为空表示没有安装包。 */
        public Builder packageHome(Path packageHome) {
            this.packageHome = packageHome;
            return this;
        }

        public Builder logsDir(Path logsDir) {
            this.logsDir = logsDir;
            return this;
        }

        public Builder env(Function<String, String> env) {
            this.env = env;
            return this;
        }

        public Builder env(Map<String, String> env) {
            this.env = env::get;
            return this;
        }

        public Builder connector(TargetConnector connector) {
            this.connector = connector;
            return this;
        }

        public InstallerRuntime build() {
            return new InstallerRuntime(this);
        }
    }

    public InstallerApplication app() {
        return app;
    }

    public ProductInfo product() {
        return product;
    }

    public Registry registry() {
        return registry;
    }

    public ComponentManifest components() {
        return components;
    }

    public ParameterCatalog parameters() {
        return parameters;
    }

    public PayloadStore payload() {
        return payload;
    }

    public Path logsDir() {
        return logsDir;
    }

    public Function<String, String> env() {
        return env;
    }

    public TargetConnector connector() {
        return connector;
    }

    public ClassLoader resourceLoader() {
        return app.resourceLoader();
    }

    public Action<?> requireAction(String name) {
        return registry.action(name).orElseThrow(() -> new IllegalArgumentException("未知动作：" + name));
    }

    /** 某个动作的空白模型（已填 apiVersion 与 action）。 */
    public ActionSpec newSpec(String actionName) {
        Action<?> a = requireAction(actionName);
        ActionSpec spec = YamlBinder.newInstance(a.specType());
        spec.setApiVersion(product.apiVersion());
        spec.setAction(a.name());
        return spec;
    }

    public ResponseFileLoader loader() {
        return new ResponseFileLoader(this);
    }

    public Engine engine() {
        return new Engine(this);
    }
}
