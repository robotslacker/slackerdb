package org.slackerdb.dbinstall.model;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.MetaType;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 集群的共享存储与 DuckLake 元数据库（响应文件 {@code shared} 段），由客户自行提供，安装器只写参数（D5）。
 * 元数据库的类型见 {@link MetaType}。
 *
 * <p>S3 凭据通过环境变量交给 DuckDB 的 httpfs 扩展（AWS_ACCESS_KEY_ID、AWS_SECRET_ACCESS_KEY、AWS_REGION、
 * DUCKDB_S3_ENDPOINT、DUCKDB_S3_USE_SSL）：dbserver 服务和安装时的探针用同一套环境变量，探针通过就说明服务也能访问。</p>
 */
public record SharedSettings(String storageType, String storagePath, String endpoint, String region,
                             String accessKey, String secretKey, MetaType metaType, String metaUrl,
                             String metaPassword, String metaPath, String restToken) {

    /** @param v 取变量的字符串值（{@code ${env:X}} 已解析） */
    public static SharedSettings fromVars(java.util.function.Function<String, String> v) {
        MetaType type = MetaType.of(v.apply(Keys.META_TYPE)).orElse(MetaType.ofUrl(v.apply(Keys.META_URL)));
        return new SharedSettings(v.apply(Keys.STORAGE_TYPE), v.apply(Keys.STORAGE_PATH),
                v.apply(Keys.STORAGE_ENDPOINT), v.apply(Keys.STORAGE_REGION),
                v.apply(Keys.STORAGE_ACCESS_KEY), v.apply(Keys.STORAGE_SECRET_KEY),
                type == null ? MetaType.MORAINE : type, v.apply(Keys.META_URL), v.apply(Keys.META_PASSWORD),
                v.apply(Keys.META_PATH), v.apply(Keys.META_REST_TOKEN));
    }

    /** 安装程序部署的 silo 也是 S3。 */
    public boolean isS3() {
        return "s3".equals(storageType) || SiloSettings.TYPE.equals(storageType);
    }

    /** 某个节点上的设置：部署 silo 时填上这个节点访问它的地址；{@code silo} 为 null 时原样返回。 */
    public SharedSettings on(SiloSettings silo, String node) {
        return silo == null ? this : new SharedSettings(storageType, storagePath, silo.endpoint(node), region, accessKey,
                secretKey, metaType, metaUrl, metaPassword, metaPath, restToken);
    }

    /** 数据和 moraine 元数据用到的存储桶。 */
    public java.util.Set<String> buckets() {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        out.add(bucket(storagePath));
        if (metaType == MetaType.MORAINE && metaPath != null && !metaPath.isBlank()) {
            out.add(bucket(metaPath));
        }
        return out;
    }

    /** {@code s3://<存储桶>/...} 的存储桶。 */
    public static String bucket(String path) {
        return path.trim().replaceFirst("^s3://", "").replaceFirst("/.*", "");
    }

    /** 共享存储根路径，保证以 / 结尾。 */
    public String root() {
        return dir(storagePath == null ? "" : storagePath.trim());
    }

    private static String dir(String p) {
        return p.endsWith("/") ? p : p + "/";
    }

    /**
     * 某个库的 {@code ducklake_path}：{@code <storage.path>/<db>/}。
     *
     * <p>moraine 的 S3 区域和地址只能从 {@code ducklake_path} 前面的 {@code <区域>:<http(s)://主机:端口>/} 取得，
     * 所以这时写成 {@code <区域>:<地址>/<存储桶>/...}。</p>
     */
    public String ducklakePath(String db) {
        String path = root() + db + "/";
        if (metaType != MetaType.MORAINE || !isS3()) {
            return path;
        }
        String r = region == null || region.isBlank() ? "us-east-1" : region.trim();
        if (endpoint == null || endpoint.isBlank()) {
            return r + ":" + path;
        }
        String e = endpoint.trim();
        e = e.endsWith("/") ? e.substring(0, e.length() - 1) : e;
        return r + ":" + (e.contains("://") ? e : "https://" + e) + "/" + path.substring("s3://".length());
    }

    /** moraine catalog 的根路径：{@code shared.metadata.path}，缺省 {@code <storage.path>/_moraine/}。 */
    public String moraineRoot() {
        return metaPath == null || metaPath.isBlank() ? root() + "_moraine/" : dir(metaPath.trim());
    }

    /** sqlite / duckdb：某个库的元数据文件所在目录 {@code <shared.metadata.path>/<db>}；其他类型为 null。 */
    public String metaDir(String db) {
        if (!metaType.isFile()) {
            return null;
        }
        String p = metaPath == null ? "" : metaPath.trim();
        String sep = p.matches("[A-Za-z]:\\\\.*|\\\\\\\\.*") ? "\\" : "/";
        return (p.endsWith("/") || p.endsWith("\\") ? p : p + sep) + db;
    }

    /** 探针文件目录：{@code <storage.path>/_install_probe/}。 */
    public String probeDir() {
        return root() + "_install_probe/";
    }

    /**
     * 写进 dbserver.conf 的 {@code ducklake_meta}。
     *
     * <ul>
     *   <li>PostgreSQL、quack：连接串加上口令参数（{@code password} / {@code token}；DuckLake 会把它们作为 META_ 选项
     *       传给元数据库）；</li>
     *   <li>moraine：{@code moraine:<根路径><db>/catalog?rest_port=<端口>}；</li>
     *   <li>sqlite、duckdb：{@code <目录>/<db>/} 下的文件。</li>
     * </ul>
     */
    public String ducklakeMeta(String db, int restPort) {
        if (metaType == MetaType.MORAINE) {
            return "moraine:" + moraineRoot() + db + "/catalog?rest_port=" + restPort;
        }
        if (metaType.isFile()) {
            String d = metaDir(db);
            String sep = d.contains("\\") ? "\\" : "/";
            return metaType == MetaType.SQLITE ? "sqlite:" + d + sep + "catalog.sqlite" : d + sep + "catalog.ducklake";
        }
        String url = metaUrl == null ? "" : metaUrl.trim();
        if (metaPassword == null || metaPassword.isEmpty()) {
            return url;
        }
        String param = (metaType == MetaType.QUACK ? "token=" : "password=") + metaPassword;
        return url + (url.contains("?") ? "&" : "?") + param;
    }

    /** 探针要访问的元数据位置：连接串（不含口令）、moraine 根路径或元数据文件目录。 */
    public String probeLocation() {
        return switch (metaType) {
            case MORAINE -> moraineRoot();
            case POSTGRES, QUACK -> metaUrl == null ? "" : metaUrl.trim();
            case SQLITE, DUCKDB -> metaPath == null ? "" : metaPath.trim();
        };
    }

    /** dbserver 服务的环境变量：S3 凭据，以及 moraine 节点之间的 token。 */
    public Map<String, String> serverEnv() {
        Map<String, String> env = storageEnv();
        if (metaType == MetaType.MORAINE) {
            put(env, "SLACKERDB_CLUSTER_REST_TOKEN", restToken);
        }
        return env;
    }

    /** dbserver 服务（和探针）需要的 S3 环境变量：凭据与 endpoint。共享文件系统时为空。 */
    public Map<String, String> storageEnv() {
        Map<String, String> env = new LinkedHashMap<>();
        if (!isS3()) {
            return env;
        }
        put(env, "AWS_ACCESS_KEY_ID", accessKey);
        put(env, "AWS_SECRET_ACCESS_KEY", secretKey);
        put(env, "AWS_REGION", region);
        put(env, "AWS_DEFAULT_REGION", region);
        if (endpoint != null && !endpoint.isBlank()) {
            String e = endpoint.trim();
            boolean ssl = !e.startsWith("http://");
            if (e.contains("://")) {
                URI u = URI.create(e);
                e = u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "");
            }
            put(env, "DUCKDB_S3_ENDPOINT", e);
            put(env, "DUCKDB_S3_USE_SSL", Boolean.toString(ssl));
        }
        return env;
    }

    private static void put(Map<String, String> env, String k, String v) {
        if (v != null && !v.isBlank()) {
            env.put(k, v.trim());
        }
    }
}
