package org.slackerdb.installer.internal.engine;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.response.YamlEmitter;
import org.slackerdb.installer.internal.response.Yamls;
import org.slackerdb.installer.internal.target.Target;
import org.slackerdb.installer.internal.target.TargetPaths;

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
            InstallMarker m = new InstallMarker();
            m.setProduct(str(data.get("product")));
            m.setVersion(str(data.get("version")));
            m.setPlatform(str(data.get("platform")));
            if (data.get("components") instanceof List<?> l) {
                List<String> c = new ArrayList<>();
                l.forEach(x -> c.add(String.valueOf(x)));
                m.setComponents(c);
            }
            m.setInstalledAt(str(data.get("installedAt")));
            m.setUpdatedAt(str(data.get("updatedAt")));
            if (m.getProduct() == null && m.getVersion() == null && m.getPlatform() == null) {
                // 空文件 / 只有注释的 YAML 会被解析成空 Map；不能当作有效安装标记
                return Optional.empty();
            }
            return Optional.of(m);
        } catch (RuntimeException e) {
            // 标记损坏时不能当作“本程序的安装”：否则会把别人的目录当成可覆盖/可删除的
            return Optional.empty();
        }
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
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
        return I18n.t("marker.header", YamlEmitter.emit(m));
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
