package org.slackerdb.dbdesk.access.dashboard;

import org.slackerdb.dbdesk.access.definitions.DefinitionBackend;
import org.slackerdb.dbdesk.access.definitions.DefinitionBackends;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 仪表板定义的读写（D1）：只是 {@link DefinitionBackend} 上 {@code dashboards} 这一类的薄封装。
 *
 * <p>后端是文件（{@code <datadir>/definitions/dashboards.json}）还是服务端
 * （{@code /definitions/dashboards}）由 {@link DefinitionBackends} 决定，这里不关心。</p>
 *
 * <p>旧版定义（数据集/图表时代，没有 {@code format: 2}）不参与列表与查找；
 * {@link #legacyIds()} / {@link #purgeLegacy()} 供界面提示与一键清理。</p>
 */
public final class DashboardStore {

    public static final String KIND = "dashboards";

    private final Supplier<DefinitionBackend> backend;

    public DashboardStore(DefinitionBackend backend) {
        this(() -> backend);
    }

    private DashboardStore(Supplier<DefinitionBackend> backend) {
        this.backend = backend;
    }

    /** 跟随当前生效的后端（文件或服务端）。 */
    public static DashboardStore defaultStore() {
        return new DashboardStore(DefinitionBackends::current);
    }

    public List<Dashboard> all() {
        List<Dashboard> dashboards = new ArrayList<>();
        for (Map<String, Object> item : backend.get().list(KIND)) {
            if (!Dashboard.isCurrentFormat(item)) {
                continue;
            }
            try {
                dashboards.add(Dashboard.fromMap(item));
            } catch (RuntimeException ignored) {
                // 单条坏定义跳过，不影响其余
            }
        }
        dashboards.sort((a, b) -> a.name().compareToIgnoreCase(b.name()));
        return dashboards;
    }

    public Optional<Dashboard> find(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        return backend.get().find(KIND, id)
                .filter(Dashboard::isCurrentFormat)
                .map(Dashboard::fromMap);
    }

    /** 新建（id 为空）或更新。同名（不同 id）拒绝。返回带 id 与新 updatedAt 的定义。 */
    public Dashboard save(Dashboard dashboard) {
        for (Dashboard existing : all()) {
            if (!existing.id().equals(dashboard.id()) && existing.name().equalsIgnoreCase(dashboard.name())) {
                throw new org.slackerdb.dbdesk.i18n.LocalizedException("error.dashboard.nameTaken", dashboard.name());
            }
        }
        return Dashboard.fromMap(backend.get().save(KIND, dashboard.toMap()));
    }

    public boolean delete(String id) {
        return backend.get().delete(KIND, id);
    }

    /** 旧版定义的 id（界面提示"有 N 个旧版定义已忽略"）。 */
    public List<String> legacyIds() {
        List<String> ids = new ArrayList<>();
        for (Map<String, Object> item : backend.get().list(KIND)) {
            if (!Dashboard.isCurrentFormat(item) && item.get("id") != null) {
                ids.add(String.valueOf(item.get("id")));
            }
        }
        return ids;
    }

    /** 删除全部旧版定义，返回删除条数。 */
    public int purgeLegacy() {
        int removed = 0;
        for (String id : legacyIds()) {
            if (backend.get().delete(KIND, id)) {
                removed++;
            }
        }
        return removed;
    }
}
