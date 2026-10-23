package org.slackerdb.dbdesk.access.portal;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** M6：门户生命周期（过期/撤销）与访问日志（文件后端）。 */
class PortalLifecycleTest {

    @TempDir
    Path tempDir;

    private static Portal portal(String expiresAt, boolean revoked) {
        return new Portal(null, "门户", "dash-1", null, 0, null, expiresAt, revoked);
    }

    @Test
    @DisplayName("未设过期 = 长期有效；过去时间 = 过期；写坏时间按过期处理（安全默认）")
    void usableAtHonoursExpiry() {
        Instant now = Instant.parse("2026-10-23T00:00:00Z");

        assertTrue(portal(null, false).usableAt(now), "无过期时间应长期有效");
        assertTrue(portal("2026-12-31T23:59:59Z", false).usableAt(now), "未来时间应有效");
        assertFalse(portal("2026-01-01T00:00:00Z", false).usableAt(now), "过去时间应过期");
        assertFalse(portal("not-a-time", false).usableAt(now), "时间写坏应判为过期（不能意外长期可访问）");
        assertFalse(portal(null, true).usableAt(now), "撤销后无论是否过期都不可用");
    }

    @Test
    @DisplayName("状态文案：有效（长期）/ 有效 / 已过期 / 已撤销")
    void statusText() {
        Instant now = Instant.parse("2026-10-23T00:00:00Z");
        assertEquals("有效（长期）", portal(null, false).statusAt(now));
        assertEquals("有效", portal("2026-12-31T23:59:59Z", false).statusAt(now));
        assertEquals("已过期", portal("2026-01-01T00:00:00Z", false).statusAt(now));
        assertEquals("已撤销", portal("2026-12-31T23:59:59Z", true).statusAt(now));
    }

    @Test
    @DisplayName("生命周期字段能落盘并读回（文件后端）")
    void persistsLifecycle() throws Exception {
        Path file = tempDir.resolve("portals.json");
        PortalStore store = new PortalStore(file);
        Portal saved = store.save(portal("2026-12-31T23:59:59Z", false));

        Portal loaded = store.find(saved.id()).orElseThrow();
        assertEquals("2026-12-31T23:59:59Z", loaded.expiresAt());
        assertFalse(loaded.revoked());

        store.save(loaded.withLifecycle(null, true));
        Portal revoked = store.find(saved.id()).orElseThrow();
        assertTrue(revoked.revoked(), "撤销标记应持久化");
        assertEquals(null, revoked.expiresAt(), "过期时间应被清空");
    }

    @Test
    @DisplayName("访问日志（文件后端）：写入两条、按 portalId 过滤、新在前")
    void accessLogFileBackend() {
        Path file = tempDir.resolve("portal-access.jsonl");
        PortalAccessLog log = new PortalAccessLog(file, null);
        assertFalse(log.serverBacked());

        assertTrue(log.record("p1", "t1", "/portal/t1"));
        assertTrue(log.record("p2", "t2", "/portal/t2"));
        assertTrue(log.record("p1", "t1", "/portal/t1?x=1"));

        List<PortalAccessLog.Entry> p1 = log.recent("p1", 10);
        assertEquals(2, p1.size(), "p1 应有两条");
        assertTrue(p1.get(0).at().compareTo(p1.get(1).at()) >= 0, "新记录应在前");
        assertEquals("p1", p1.get(0).portalId());

        assertEquals(3, log.recent(null, 10).size(), "不过滤应返回全部");
        assertEquals(1, log.recent("p2", 10).size());
    }

    @Test
    @DisplayName("访问日志：文件损坏行被跳过，不影响其它条目")
    void accessLogSkipsBadLines() throws Exception {
        Path file = tempDir.resolve("portal-access.jsonl");
        Files.writeString(file, "not-json\n{\"portalId\":\"p1\",\"token\":\"t\",\"path\":\"/p\",\"at\":\"2026-10-23T00:00:00Z\"}\n");
        PortalAccessLog log = new PortalAccessLog(file, null);
        assertEquals(1, log.recent(null, 10).size());
    }
}
