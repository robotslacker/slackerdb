package org.slackerdb.installer.internal;

import org.slackerdb.installer.internal.component.ComponentManifest;
import org.slackerdb.installer.internal.engine.Engine;
import org.slackerdb.installer.internal.engine.ExecutionListener;
import org.slackerdb.installer.internal.payload.PayloadStore;
import org.slackerdb.installer.internal.service.ServiceManager;
import org.slackerdb.installer.internal.service.SystemdServiceManager;
import org.slackerdb.installer.internal.service.WinswServiceManager;
import org.slackerdb.installer.internal.target.Platform;
import org.slackerdb.installer.internal.target.TargetConnector;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * 一次安装器进程的运行环境：产品信息、组件清单、安装包 payload、环境变量、节点连接方式、服务托管方式。
 * 终端和 Web 共用同一个实例。
 */
public final class InstallerRuntime {

    private final ProductInfo product;
    private final ClassLoader resourceLoader;
    private final ComponentManifest components;
    private final PayloadStore payload;
    private final Path logsDir;
    private final Function<String, String> env;
    private final TargetConnector connector;
    private final List<ServiceManager> serviceManagers;
    private final List<ExecutionListener> listeners;
    private final Platform localPlatform;
    private final int parallelism;

    private InstallerRuntime(Builder b) {
        this.product = b.product;
        this.resourceLoader = b.resourceLoader;
        this.components = ComponentManifest.load(b.resourceLoader, b.componentsResource);
        this.payload = b.packageHome == null ? PayloadStore.none() : new PayloadStore(b.packageHome);
        this.logsDir = b.logsDir != null ? b.logsDir
                : (b.packageHome != null ? b.packageHome.resolve("logs") : Path.of("logs"));
        this.env = b.env;
        this.connector = b.connector;
        List<ServiceManager> sm = new ArrayList<>(b.serviceManagers);
        sm.add(new SystemdServiceManager());
        sm.add(new WinswServiceManager());
        this.serviceManagers = List.copyOf(sm);
        this.listeners = List.copyOf(b.listeners);
        this.localPlatform = b.localPlatform != null ? b.localPlatform : Platform.local();
        this.parallelism = b.parallelism;
    }

    public static Builder builder(ProductInfo product, ClassLoader resourceLoader) {
        return new Builder(product, resourceLoader);
    }

    public static final class Builder {
        private final ProductInfo product;
        private final ClassLoader resourceLoader;
        private String componentsResource = "components.yaml";
        private Path packageHome;
        private Path logsDir;
        private Function<String, String> env = System::getenv;
        private TargetConnector connector = TargetConnector.standard();
        private final List<ServiceManager> serviceManagers = new ArrayList<>();
        private final List<ExecutionListener> listeners = new ArrayList<>();
        private Platform localPlatform;
        private int parallelism = 4;

        private Builder(ProductInfo product, ClassLoader resourceLoader) {
            this.product = product;
            this.resourceLoader = resourceLoader;
        }

        public Builder componentsResource(String resource) {
            this.componentsResource = resource;
            return this;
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

        /** 额外的服务托管方式，排在内置 systemd/WinSW 之前。 */
        public Builder serviceManager(ServiceManager m) {
            serviceManagers.add(m);
            return this;
        }

        public Builder listener(ExecutionListener l) {
            listeners.add(l);
            return this;
        }

        /** 本机平台（测试时可以假装成别的平台）。 */
        public Builder localPlatform(Platform p) {
            this.localPlatform = p;
            return this;
        }

        /** 同时操作的节点数。 */
        public Builder parallelism(int n) {
            this.parallelism = n;
            return this;
        }

        public InstallerRuntime build() {
            return new InstallerRuntime(this);
        }
    }

    public ProductInfo product() {
        return product;
    }

    public ComponentManifest components() {
        return components;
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
        return resourceLoader;
    }

    public List<ExecutionListener> listeners() {
        return listeners;
    }

    public Optional<ServiceManager> serviceManagerFor(Platform platform) {
        return serviceManagers.stream().filter(m -> m.supports(platform)).findFirst();
    }

    public Optional<ServiceManager> serviceManager(String id) {
        return serviceManagers.stream().filter(m -> m.id().equals(id)).findFirst();
    }

    public Platform localPlatform() {
        return localPlatform;
    }

    public int parallelism() {
        return parallelism;
    }

    public Engine engine() {
        return new Engine(this);
    }
}
