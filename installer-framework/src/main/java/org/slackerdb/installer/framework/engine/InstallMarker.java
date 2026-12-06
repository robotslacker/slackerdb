package org.slackerdb.installer.framework.engine;

import org.slackerdb.installer.framework.response.ValidationErrors;
import org.slackerdb.installer.framework.response.YamlBinder;
import org.slackerdb.installer.framework.response.YamlEmitter;
import org.slackerdb.installer.framework.response.Yamls;
import org.slackerdb.installer.framework.target.Target;
import org.slackerdb.installer.framework.target.TargetPaths;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 安装标记文件 {@code <installDir>/.installed}（YAML）：证明该目录是本程序安装的。
 * 只有带标记的目录才允许被覆盖或删除。
 */
public class InstallMarker {

    public static final String FILE = ".installed";

    private String product;
    private String version;
    private String platform;
    private List<String> components = new ArrayList<>();
    private String installedAt;
    private String updatedAt;

    public static String path(String installDir) {
        return TargetPaths.join(installDir, FILE);
    }

    /** 读取标记；没有或无法解析时为空。 */
    public static Optional<InstallMarker> read(Target target, String installDir) {
        String p = path(installDir);
        if (!target.exists(p)) {
            return Optional.empty();
        }
        try {
            Map<String, Object> data = Yamls.parseMap(target.readText(p));
            InstallMarker m = YamlBinder.bind(data, InstallMarker.class, new ValidationErrors());
            return Optional.of(m);
        } catch (RuntimeException e) {
            return Optional.of(new InstallMarker());
        }
    }

    public String render() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("product", product);
        m.put("version", version);
        m.put("platform", platform);
        m.put("components", components);
        m.put("installedAt", installedAt);
        m.put("updatedAt", updatedAt);
        m.values().removeIf(v -> v == null);
        return "# 本目录由安装程序管理，请勿删除此文件\n" + YamlEmitter.emit(m);
    }

    public String getProduct() {
        return product;
    }

    public void setProduct(String product) {
        this.product = product;
    }

    public String getVersion() {
        return version;
    }

    public void setVersion(String version) {
        this.version = version;
    }

    public String getPlatform() {
        return platform;
    }

    public void setPlatform(String platform) {
        this.platform = platform;
    }

    public List<String> getComponents() {
        return components;
    }

    public void setComponents(List<String> components) {
        this.components = components;
    }

    public String getInstalledAt() {
        return installedAt;
    }

    public void setInstalledAt(String installedAt) {
        this.installedAt = installedAt;
    }

    public String getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(String updatedAt) {
        this.updatedAt = updatedAt;
    }
}
