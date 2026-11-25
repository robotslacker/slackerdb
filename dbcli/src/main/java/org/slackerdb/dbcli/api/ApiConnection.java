package org.slackerdb.dbcli.api;

/**
 * {@code _API USING} 自动加载的一条 REST 连接定义。
 *
 * <p>{@code _API USING <name> <METHOD> <path>} 用 {@link #baseUrl()} 拼 URL，并把
 * {@link #authHeaderName()}/{@link #authHeaderValue()}/{@link #authHeaderPrefix()} 作为默认
 * 认证头；显式 {@code header=} 可以覆盖同名头。</p>
 *
 * @param name            连接名（{@code USING} 引用）
 * @param baseUrl         基地址（已去掉末尾 {@code /}）
 * @param authHeaderName  认证头名；空表示没有默认认证头
 * @param authHeaderValue 认证头值
 * @param authHeaderPrefix 认证头前缀（例如 {@code Bearer }，原样拼接）
 */
public record ApiConnection(String name, String baseUrl, String authHeaderName,
                            String authHeaderValue, String authHeaderPrefix) {

    public ApiConnection {
        name = name == null ? "" : name.strip();
        baseUrl = stripTrailingSlash(baseUrl);
        // 名字去掉首尾空白；值/前缀保留原样（"Bearer " 的尾随空格有语义）
        authHeaderName = authHeaderName == null ? "" : authHeaderName.strip();
        authHeaderValue = authHeaderValue == null ? "" : authHeaderValue;
        authHeaderPrefix = authHeaderPrefix == null ? "" : authHeaderPrefix;
    }

    /** 拼接后的认证头值（前缀 + 值，不额外补空格）。 */
    public String authValue() {
        return authHeaderPrefix + authHeaderValue;
    }

    /** 是否有可用的默认认证头。 */
    public boolean hasAuthHeader() {
        return !authHeaderName.isBlank();
    }

    /** {@code baseUrl} + {@code path}（两边的斜杠只保留一个；绝对 URL 原样使用）。 */
    public String resolve(String path) {
        String value = path == null ? "" : path.strip();
        if (value.regionMatches(true, 0, "http://", 0, 7)
                || value.regionMatches(true, 0, "https://", 0, 8)) {
            return value;
        }
        if (value.isEmpty()) {
            return baseUrl;
        }
        if (value.startsWith("/")) {
            return baseUrl + value;
        }
        return baseUrl + "/" + value;
    }

    private static String stripTrailingSlash(String value) {
        String text = value == null ? "" : value.strip();
        while (text.endsWith("/")) {
            text = text.substring(0, text.length() - 1);
        }
        return text;
    }


}
