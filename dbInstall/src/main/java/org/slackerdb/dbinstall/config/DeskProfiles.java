package org.slackerdb.dbinstall.config;

import org.slackerdb.dbinstall.model.Instance;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/**
 * 维护 dbdesk 的连接列表 {@code node/dbdesk-profiles.json}（格式与 dbdesk 的 {@code DbDeskProfileStore} 相同，D14 / 6.1）。
 *
 * <p>只处理安装器自己的条目：alias 等于本节点某个实例名、且 host 为 {@code 127.0.0.1}。用户在 dbdesk
 * 里自己加的连接、界面语言、最近使用的连接（lastAlias）一律保留。</p>
 */
public final class DeskProfiles {

    public static final String LOCAL_HOST = "127.0.0.1";
    private static final ObjectMapper JSON = new ObjectMapper();

    private DeskProfiles() {
    }

    /**
     * @param existing 现有文件内容（没有文件时为 null；内容损坏时当作空文件，原内容由调用方备份）
     * @param present  本节点现有的实例：每个一条
     * @param removed  已删除的实例名：去掉它们的条目
     * @return 新的文件内容
     */
    public static String sync(String existing, Collection<Instance> present, Collection<String> removed) {
        ObjectNode root = parse(existing);
        Set<String> managed = new HashSet<>(removed);
        present.forEach(i -> managed.add(i.name()));
        ArrayNode old = root.get("profiles") instanceof ArrayNode a ? a : JSON.createArrayNode();
        ArrayNode profiles = JSON.createArrayNode();
        for (JsonNode p : old) {
            boolean ours = managed.contains(text(p, "alias")) && LOCAL_HOST.equals(text(p, "host"));
            if (!ours) {
                profiles.add(p);
            }
        }
        for (Instance i : present) {
            ObjectNode p = JSON.createObjectNode();
            p.put("alias", i.name());
            p.put("host", LOCAL_HOST);
            p.put("databasePort", i.port());
            if (i.portX() > 0) {
                p.put("managementPort", i.portX());
            }
            p.put("database", i.name());
            profiles.add(p);
        }
        if (!root.has("version")) {
            root.put("version", 3);
        }
        root.set("profiles", profiles);
        if (root.has("lastAlias") && removed.contains(text(root, "lastAlias"))) {
            root.remove("lastAlias");
        }
        return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n";
    }

    /** 文件能否解析（不能时调用方先备份再重写）。 */
    public static boolean isValid(String text) {
        if (text == null || text.isBlank()) {
            return true;
        }
        try {
            return JSON.readTree(text) instanceof ObjectNode;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static ObjectNode parse(String text) {
        if (text == null || text.isBlank()) {
            return JSON.createObjectNode();
        }
        try {
            JsonNode n = JSON.readTree(text);
            return n instanceof ObjectNode o ? o : JSON.createObjectNode();
        } catch (RuntimeException e) {
            return JSON.createObjectNode();
        }
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? null : v.asString();
    }
}
