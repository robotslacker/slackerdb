package org.slackerdb.dbdesk.access.portal;

import org.slackerdb.dbdesk.access.definitions.DefinitionBackend;
import org.slackerdb.dbdesk.access.definitions.DefinitionBackends;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 门户定义的读写（D1）：{@link DefinitionBackend} 上 {@code portals} 这一类的薄封装，
 * 外加两条约束：名称唯一、发布路径全局唯一。
 */
public final class PortalStore {

    public static final String KIND = "portals";

    private final Supplier<DefinitionBackend> backend;

    public PortalStore(DefinitionBackend backend) {
        this(() -> backend);
    }

    private PortalStore(Supplier<DefinitionBackend> backend) {
        this.backend = backend;
    }

    public static PortalStore defaultStore() {
        return new PortalStore(DefinitionBackends::current);
    }

    public List<Portal> all() {
        List<Portal> portals = new ArrayList<>();
        for (Map<String, Object> item : backend.get().list(KIND)) {
            if (!Portal.isCurrentFormat(item)) {
                continue;
            }
            try {
                portals.add(Portal.fromMap(item));
            } catch (RuntimeException ignored) {
                // 单条坏定义跳过
            }
        }
        portals.sort((a, b) -> a.name().compareToIgnoreCase(b.name()));
        return portals;
    }

    /** 菜单里引用了这个仪表板的门户（删除仪表板前提示用）。 */
    public List<Portal> referencing(String dashboardId) {
        return all().stream()
                .filter(portal -> portal.leaves().stream().anyMatch(item -> dashboardId.equals(item.dashboardId())))
                .toList();
    }

    public Optional<Portal> find(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        return backend.get().find(KIND, id).filter(Portal::isCurrentFormat).map(Portal::fromMap);
    }

    /** 已发布门户按路径查找（门户运行页用）。 */
    public Optional<Portal> findPublished(String path) {
        String normalized;
        try {
            normalized = Portal.normalizePath(path);
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
        if (normalized == null) {
            return Optional.empty();
        }
        return all().stream().filter(portal -> normalized.equals(portal.publishPath())).findFirst();
    }

    public Portal save(Portal portal) {
        for (Portal existing : all()) {
            if (existing.id().equals(portal.id())) {
                continue;
            }
            if (existing.name().equalsIgnoreCase(portal.name())) {
                throw new org.slackerdb.dbdesk.i18n.LocalizedException("error.portal.nameTaken", portal.name());
            }
            if (portal.publishPath() != null && portal.publishPath().equals(existing.publishPath())) {
                throw new org.slackerdb.dbdesk.i18n.LocalizedException("error.portal.publishPathTaken",
                        portal.publishPath(), existing.name());
            }
        }
        return Portal.fromMap(backend.get().save(KIND, portal.toMap()));
    }

    /** 发布：配置访问地址 {@code /p/{path}}。 */
    public Portal publish(String id, String path) {
        Portal portal = find(id).orElseThrow(() ->
                new org.slackerdb.dbdesk.i18n.LocalizedException("error.portal.notFound", id));
        String normalized = Portal.normalizePath(path);
        if (normalized == null) {
            throw new org.slackerdb.dbdesk.i18n.LocalizedException("error.portal.publishPathInvalid", path);
        }
        return save(portal.withPublishPath(normalized));
    }

    /** 撤销发布：清空访问地址，原地址立即失效。 */
    public Portal unpublish(String id) {
        Portal portal = find(id).orElseThrow(() ->
                new org.slackerdb.dbdesk.i18n.LocalizedException("error.portal.notFound", id));
        return save(portal.withPublishPath(null));
    }

    public boolean delete(String id) {
        return backend.get().delete(KIND, id);
    }

    public List<String> legacyIds() {
        List<String> ids = new ArrayList<>();
        for (Map<String, Object> item : backend.get().list(KIND)) {
            if (!Portal.isCurrentFormat(item) && item.get("id") != null) {
                ids.add(String.valueOf(item.get("id")));
            }
        }
        return ids;
    }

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
