package org.slackerdb.installer.framework;

/**
 * 产品信息。
 *
 * @param id          产品标识（小写，用于文件名和日志名），如 {@code slackerdb}
 * @param displayName 显示名，如 {@code SlackerDB}
 * @param version     产品版本，写入安装标记文件
 * @param apiVersion  响应文件格式版本，如 {@code dbinstall/v1}；加载时核对
 */
public record ProductInfo(String id, String displayName, String version, String apiVersion) {

    /** 从类所在 jar 的 MANIFEST {@code Implementation-Version} 读取版本，读不到时为 {@code dev}。 */
    public static String versionOf(Class<?> type) {
        String v = type.getPackage() == null ? null : type.getPackage().getImplementationVersion();
        return v == null || v.isBlank() ? "dev" : v;
    }
}
