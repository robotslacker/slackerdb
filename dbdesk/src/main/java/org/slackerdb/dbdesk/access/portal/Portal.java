package org.slackerdb.dbdesk.access.portal;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;

/**
 * 数据门户：某个仪表板的**只读分享**。
 *
 * <p>门户 = 仪表板 + 随机 token + 自动刷新间隔。用 token 而不是账号：内网场景下"拿到链接就能看"
 * 已经够用，而引入账号体系会把 M4 拖成大工程；要做 RBAC 时换的是鉴权层，数据模型不用改。</p>
 *
 * <p>token 用 128 位随机数（32 个十六进制字符），不可枚举；门户页面不加载任何编辑入口。</p>
 */
public record Portal(String id, String name, String dashboardId, String token,
                     int autoRefreshSeconds, String updatedAt) {

    private static final SecureRandom RANDOM = new SecureRandom();

    public Portal {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("portal name must not be blank");
        }
        if (dashboardId == null || dashboardId.isBlank()) {
            throw new IllegalArgumentException("portal must reference a dashboard");
        }
        id = id == null || id.isBlank() ? UUID.randomUUID().toString() : id.strip();
        name = name.strip();
        dashboardId = dashboardId.strip();
        token = token == null || token.isBlank() ? newToken() : token.strip().toLowerCase(Locale.ROOT);
        autoRefreshSeconds = Math.max(0, Math.min(3_600, autoRefreshSeconds));
        updatedAt = updatedAt == null || updatedAt.isBlank() ? Instant.now().toString() : updatedAt;
    }

    /** 新的分享 token（32 位十六进制）。 */
    public static String newToken() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    public Portal withAutoRefresh(int seconds) {
        return new Portal(id, name, dashboardId, token, seconds, Instant.now().toString());
    }
}
