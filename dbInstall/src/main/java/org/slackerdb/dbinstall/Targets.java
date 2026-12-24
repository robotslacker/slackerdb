package org.slackerdb.dbinstall;

import java.util.List;
import java.util.function.Function;

/** 集群模式下每种操作要执行的节点（安装页与检查共用）。null 表示全部节点。 */
public final class Targets {

    private Targets() {
    }

    public static List<String> of(Operation op, Function<String, List<String>> list) {
        List<String> nodes = switch (op) {
            case INSTALL, ALTER_DATABASE -> null;
            case ADD_NODES -> list.apply(Keys.ADD_NODES);
            case REMOVE_NODES -> list.apply(Keys.REMOVE_NODES);
            case CREATE_DATABASE -> list.apply(Keys.DB_NODES);
            case DROP_DATABASE -> list.apply(Keys.DROP_NODES);
        };
        return nodes == null || nodes.isEmpty() ? null : nodes;
    }

    /** 创建数据库的节点（install 时一并创建的也按 {@code database.nodes}）。null 表示全部节点。 */
    public static List<String> ofNewDatabase(Function<String, List<String>> list) {
        return of(Operation.CREATE_DATABASE, list);
    }

    /** 这个节点是否在本次操作的范围内。 */
    public static boolean includes(Operation op, Function<String, List<String>> list, String node) {
        List<String> t = of(op, list);
        return t == null || t.contains(node);
    }
}
