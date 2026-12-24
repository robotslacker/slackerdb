package org.slackerdb.dbinstall;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/** cluster-lake 数据库的 DuckLake 元数据库类型（{@code shared.metadata.type}）。 */
public enum MetaType {

    /** 元数据放在共享存储上，dbserver 自动选主。缺省类型。 */
    MORAINE("moraine", "moraine"),
    POSTGRES("postgres", "postgres_scanner"),
    /** 每个库一个 SQLite 文件，只能用于一个节点。 */
    SQLITE("sqlite", "sqlite_scanner"),
    /** 每个库一个 DuckDB 文件，只能用于一个节点。 */
    DUCKDB("duckdb", null),
    QUACK("quack", "quack");

    private final String value;
    private final String extension;

    MetaType(String value, String extension) {
        this.value = value;
        this.extension = extension;
    }

    public String value() {
        return value;
    }

    /** 除 DuckLake 之外需要的 DuckDB 扩展；没有时为 null。moraine 自带 DuckLake。 */
    public String extension() {
        return extension;
    }

    /** 需要的离线扩展（不含 S3 用的 httpfs；moraine 总是需要 httpfs）。 */
    public List<String> extensions() {
        return switch (this) {
            case MORAINE -> List.of("httpfs", "moraine");
            // quack 通过 HTTP 访问服务
            case QUACK -> List.of("httpfs", "ducklake", "quack");
            case DUCKDB -> List.of("ducklake");
            default -> List.of("ducklake", extension);
        };
    }

    /** 通过网络访问的元数据服务：用连接串和口令，多个库共用，每个库一个 schema。 */
    public boolean isService() {
        return this == POSTGRES || this == QUACK;
    }

    /** 节点本地的元数据文件。 */
    public boolean isFile() {
        return this == SQLITE || this == DUCKDB;
    }

    public static Optional<MetaType> of(String value) {
        return Arrays.stream(values()).filter(t -> t.value.equals(value)).findFirst();
    }

    /** 没有写类型的响应文件（只支持 PostgreSQL 和 quack 时写的）：按连接串判断；没有连接串时为 null。 */
    public static MetaType ofUrl(String url) {
        String u = url == null ? "" : url.trim();
        return u.startsWith("postgres:") ? POSTGRES : u.startsWith("quack:") ? QUACK : null;
    }
}
