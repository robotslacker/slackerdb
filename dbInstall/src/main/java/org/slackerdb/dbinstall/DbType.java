package org.slackerdb.dbinstall;

import java.util.Arrays;
import java.util.Optional;

/** 数据库实例的类型（{@code database.type}）。 */
public enum DbType {
    /** 本地 DuckDB 文件，单节点。 */
    STANDALONE("standalone"),
    /** DuckLake，元数据和数据都在本地，单节点。 */
    STANDALONE_LAKE("standalone-lake"),
    /** DuckLake，使用部署时配置的共享存储和元数据库，可以跨多个节点。 */
    CLUSTER_LAKE("cluster-lake");

    private final String value;

    DbType(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }

    public static Optional<DbType> of(String value) {
        return Arrays.stream(values()).filter(t -> t.value.equals(value)).findFirst();
    }

    /** 只能部署在一个节点上，需要本地数据目录。 */
    public boolean isSingleNode() {
        return this != CLUSTER_LAKE;
    }
}
