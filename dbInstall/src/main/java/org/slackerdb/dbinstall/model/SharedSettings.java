package org.slackerdb.dbinstall.model;

import org.slackerdb.dbinstall.Keys;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 集群的共享存储与 DuckLake 元数据库（响应文件 {@code shared} 段），由客户自行提供，安装器只写参数（D5）。
 *
 * <p>S3 凭据通过环境变量交给 DuckDB 的 httpfs 扩展（AWS_ACCESS_KEY_ID、AWS_SECRET_ACCESS_KEY、AWS_REGION、
 * DUCKDB_S3_ENDPOINT、DUCKDB_S3_USE_SSL）：dbserver 服务和安装时的探针用同一套环境变量，探针通过就说明服务也能访问。</p>
 */
public record SharedSettings(String storageType, String storagePath, String endpoint, String region,
                             String accessKey, String secretKey, String metaUrl, String metaPassword) {

    /** @param v 取变量的字符串值（{@code ${env:X}} 已解析） */
    public static SharedSettings fromVars(java.util.function.Function<String, String> v) {
        return new SharedSettings(v.apply(Keys.STORAGE_TYPE), v.apply(Keys.STORAGE_PATH),
                v.apply(Keys.STORAGE_ENDPOINT), v.apply(Keys.STORAGE_REGION),
                v.apply(Keys.STORAGE_ACCESS_KEY), v.apply(Keys.STORAGE_SECRET_KEY),
                v.apply(Keys.META_URL), v.apply(Keys.META_PASSWORD));
    }

    public boolean isS3() {
        return "s3".equals(storageType);
    }

    /** 共享存储根路径，保证以 / 结尾。 */
    public String root() {
        String p = storagePath == null ? "" : storagePath.trim();
        return p.endsWith("/") ? p : p + "/";
    }

    /** 某个库的 DuckLake 数据路径：{@code <storage.path>/<db>/}。 */
    public String ducklakePath(String db) {
        return root() + db + "/";
    }

    /** 探针文件目录：{@code <storage.path>/_install_probe/}。 */
    public String probeDir() {
        return root() + "_install_probe/";
    }

    /** 元数据库使用 quack 协议（口令作为 token 传递）。 */
    public boolean isQuack() {
        return metaUrl != null && metaUrl.trim().startsWith("quack:");
    }

    /**
     * 写进 dbserver.conf 的 {@code ducklake_meta}：连接串加上口令参数
     * （PostgreSQL 为 {@code password}，quack 为 {@code token}；DuckLake 会把它们作为 META_ 选项传给元数据库）。
     */
    public String ducklakeMeta() {
        String url = metaUrl == null ? "" : metaUrl.trim();
        if (metaPassword == null || metaPassword.isEmpty()) {
            return url;
        }
        String param = (isQuack() ? "token=" : "password=") + metaPassword;
        return url + (url.contains("?") ? "&" : "?") + param;
    }

    /** dbserver 服务（和探针）需要的环境变量：S3 凭据与 endpoint。共享文件系统时为空。 */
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
