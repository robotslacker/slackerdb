package org.slackerdb.dbdesk.access.dashboard;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 仪表板定义的本地存储（{@code ~/.dbdesk/dashboards.json}，原子写）。
 * 约定与数据集/图表存储一致：坏文件降级、坏条目跳过、同名拒绝。
 */
public final class DashboardStore {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Path file;

    public DashboardStore(Path file) {
        this.file = file;
    }

    /** 默认 {@code ~/.dbdesk/dashboards.json}；可用 {@code -Ddbdesk.dashboards.file=…} 覆盖。 */
    public static DashboardStore defaultStore() {
        String override = System.getProperty("dbdesk.dashboards.file");
        Path path = override != null && !override.isBlank()
                ? Path.of(override)
                : Path.of(System.getProperty("user.home"), ".dbdesk", "dashboards.json");
        return new DashboardStore(path);
    }

    public Path file() {
        return file;
    }

    public List<Dashboard> all() {
        List<Dashboard> dashboards = load();
        dashboards.sort((a, b) -> a.name().compareToIgnoreCase(b.name()));
        return dashboards;
    }

    public Optional<Dashboard> find(String idOrName) {
        if (idOrName == null || idOrName.isBlank()) {
            return Optional.empty();
        }
        for (Dashboard dashboard : load()) {
            if (dashboard.id().equals(idOrName) || dashboard.name().equals(idOrName)) {
                return Optional.of(dashboard);
            }
        }
        return Optional.empty();
    }

    public Dashboard save(Dashboard dashboard) throws IOException {
        List<Dashboard> dashboards = load();
        for (Dashboard existing : dashboards) {
            if (!existing.id().equals(dashboard.id()) && existing.name().equals(dashboard.name())) {
                throw new IllegalArgumentException("dashboard name already exists: " + dashboard.name());
            }
        }
        boolean replaced = false;
        for (int i = 0; i < dashboards.size(); i++) {
            if (dashboards.get(i).id().equals(dashboard.id())) {
                dashboards.set(i, dashboard);
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            dashboards.add(dashboard);
        }
        write(dashboards);
        return dashboard;
    }

    public boolean delete(String id) throws IOException {
        List<Dashboard> dashboards = load();
        boolean removed = dashboards.removeIf(dashboard -> dashboard.id().equals(id));
        if (removed) {
            write(dashboards);
        }
        return removed;
    }

    private List<Dashboard> load() {
        List<Dashboard> dashboards = new ArrayList<>();
        if (!Files.isRegularFile(file)) {
            return dashboards;
        }
        try {
            JsonNode root = JSON.readTree(Files.readString(file, StandardCharsets.UTF_8));
            JsonNode array = root.path("dashboards");
            if (!array.isArray()) {
                return dashboards;
            }
            for (JsonNode node : array) {
                try {
                    dashboards.add(readDashboard(node));
                } catch (RuntimeException ignored) {
                    // 单条坏定义跳过
                }
            }
        } catch (Exception ignored) {
            // 坏文件当空
        }
        return dashboards;
    }

    private void write(List<Dashboard> dashboards) throws IOException {
        ObjectNode root = JSON.createObjectNode();
        root.put("version", 1);
        ArrayNode array = root.putArray("dashboards");
        for (Dashboard dashboard : dashboards) {
            ObjectNode node = array.addObject();
            node.put("id", dashboard.id());
            node.put("name", dashboard.name());
            node.put("updatedAt", dashboard.updatedAt());
            ArrayNode filters = node.putArray("filters");
            for (Dashboard.Filter filter : dashboard.filters()) {
                ObjectNode f = filters.addObject();
                f.put("name", filter.name());
                f.put("type", filter.type());
                f.put("defaultValue", filter.defaultValue());
            }
            ArrayNode cards = node.putArray("cards");
            for (Dashboard.Card card : dashboard.cards()) {
                ObjectNode c = cards.addObject();
                c.put("chartId", card.chartId());
                c.put("x", card.x());
                c.put("y", card.y());
                c.put("w", card.w());
                c.put("h", card.h());
            }
        }
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temp, JSON.writeValueAsString(root), StandardCharsets.UTF_8);
        try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicMoveUnsupported) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static Dashboard readDashboard(JsonNode node) {
        List<Dashboard.Filter> filters = new ArrayList<>();
        for (JsonNode f : node.path("filters")) {
            filters.add(new Dashboard.Filter(f.path("name").asString(""),
                    f.path("type").asString("text"), f.path("defaultValue").asString("")));
        }
        List<Dashboard.Card> cards = new ArrayList<>();
        for (JsonNode c : node.path("cards")) {
            cards.add(new Dashboard.Card(c.path("chartId").asString(""),
                    c.path("x").asInt(0), c.path("y").asInt(0),
                    c.path("w").asInt(6), c.path("h").asInt(4)));
        }
        return new Dashboard(node.path("id").asString(""),
                node.path("name").asString(""), filters, cards, node.path("updatedAt").asString(""));
    }
}
