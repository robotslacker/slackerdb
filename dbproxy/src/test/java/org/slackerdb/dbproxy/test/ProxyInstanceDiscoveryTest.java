package org.slackerdb.dbproxy.test;

import ch.qos.logback.classic.Logger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slackerdb.common.discovery.Announcement;
import org.slackerdb.dbproxy.server.PostgresProxyTarget;
import org.slackerdb.dbproxy.server.ProxyInstance;
import org.slackerdb.dbproxy.server.ProxyTargetGroup;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 组播发现落到代理状态上的行为验收：登记、幂等刷新、多后端轮询、BYE 精确摘除、租约过期。
 *
 * <h3>核心语义</h3>
 * <ul>
 *   <li>一个别名可以对应多台后端；每台按 {@code host:port} 独立续租、独立过期；</li>
 *   <li>数据面是<b>连接级 Round-Robin</b>：每次 {@code resolveTarget} 取下一台，选定后整条连接钉住；</li>
 *   <li>BYE 只摘除报文指定的那一台，不能把同一别名下的兄弟节点一起删掉。</li>
 * </ul>
 *
 * <p>断言消息用英文：surefire 在中文控制台上会把非 ASCII 打成乱码。</p>
 */
class ProxyInstanceDiscoveryTest {
    private static ProxyInstance newProxyInstance() throws Exception {
        ProxyInstance proxyInstance = new ProxyInstance(
                new org.slackerdb.dbproxy.configuration.ServerConfiguration());
        // 生产路径下 logger 一定在 start() 里先于任何通告被赋值；这里手工补上，
        // 免得为了一个单元测试去真的起一套监听端口
        proxyInstance.logger = (Logger) LoggerFactory.getLogger("test");
        return proxyInstance;
    }

    private static Announcement hello(String name, String host, int port, int portX) {
        return Announcement.hello(name, name, host, port, portX, "0.2.3", 1);
    }

    private static PostgresProxyTarget endpoint(ProxyInstance proxyInstance, String alias,
                                                String host, int port) {
        ProxyTargetGroup group = proxyInstance.proxyTargets.get(alias);
        assertNotNull(group, "alias [" + alias + "] must be registered");
        PostgresProxyTarget target = group.find(host, port);
        assertNotNull(target, "endpoint " + host + ":" + port + " must exist");
        return target;
    }

    /** 断言下一次选路落在这台；同时推进轮询游标。 */
    private static void assertNext(ProxyInstance proxyInstance, String alias, String expectedHost) {
        ProxyInstance.RouteTarget route = proxyInstance.resolveTarget(alias);
        assertNotNull(route, "alias [" + alias + "] must be routable");
        assertEquals(expectedHost, route.host(), "unexpected round-robin target for [" + alias + "]");
    }

    /** 管理面下一次选路的 base URL；没有可用管理口时返回 null。 */
    private static String managementUrl(ProxyInstance proxyInstance, String alias) {
        ProxyInstance.ManagementTarget target = proxyInstance.resolveManagementTarget(alias);
        return target == null ? null : target.baseUrl();
    }

    /** WebSocket 握手下一次选路的 base URL；没有可用管理口时返回 null。 */
    private static String webSocketManagementUrl(ProxyInstance proxyInstance, String alias) {
        ProxyInstance.ManagementTarget target = proxyInstance.resolveWebSocketTarget(alias);
        return target == null ? null : target.baseUrl();
    }

    // ------------------------------------------------------------------ 登记

    @Test
    @DisplayName("HELLO 登记 endpoint：地址取数据报源地址，期限取协议租约")
    void helloRegistersTarget() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();

        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, 8000),
                InetAddress.getByName("192.168.1.50"));

        PostgresProxyTarget target = endpoint(proxyInstance, "mydb", "192.168.1.50", 5432);
        assertEquals("mydb", target.database);
        assertEquals(8000, target.portX);
        assertTrue(target.leaseExpireAtMs > System.currentTimeMillis(),
                "a discovered target must carry a future lease");
    }

    @Test
    @DisplayName("别名可以与库名不同：报文里的 alias 字段决定选路用的名字")
    void aliasMayDifferFromDatabaseName() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();

        proxyInstance.applyAnnouncement(
                Announcement.hello("mydb", "reporting", "10.9.9.9", 5432, -1, "", 1),
                InetAddress.getByName("192.168.1.50"));

        assertNull(proxyInstance.lookupTarget("mydb"));
        assertEquals("mydb", proxyInstance.lookupTarget("reporting").database);
    }

    @Test
    @DisplayName("重复的同一条通告是幂等的：组里不重复、创建时间不变、租约被续期")
    void repeatedAnnouncementIsIdempotent() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();
        InetAddress source = InetAddress.getByName("192.168.1.50");

        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, 8000), source);
        PostgresProxyTarget first = endpoint(proxyInstance, "mydb", "192.168.1.50", 5432);
        LocalDateTime firstCreated = first.createdDateTime;
        long firstLease = first.leaseExpireAtMs;

        // 模拟下一个通告周期：租约必须往后推，但列表不能变长
        Thread.sleep(5);
        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, 8000), source);

        ProxyTargetGroup refreshed = proxyInstance.proxyTargets.get("mydb");
        assertEquals(1, refreshed.size(), "a repeated HELLO must not append a duplicate endpoint");
        PostgresProxyTarget second = refreshed.primary();
        assertNotSame(first, second, "the entry is replaced, so readers always see fully built fields");
        assertEquals(firstCreated, second.createdDateTime, "首次登记时间必须保留");
        assertTrue(second.leaseExpireAtMs >= firstLease, "each announcement must renew the lease");
    }

    // ------------------------------------------------------------------ 多后端与轮询

    @Test
    @DisplayName("同别名两台后端：组里两台都在，新建连接按排序顺序轮询")
    void twoBackendsSameAliasAreRoundRobined() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();

        // 故意先登记 .60 再登记 .50：轮询顺序由排序决定，而不是登记顺序
        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, -1),
                InetAddress.getByName("192.168.1.60"));
        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, -1),
                InetAddress.getByName("192.168.1.50"));

        ProxyTargetGroup group = proxyInstance.proxyTargets.get("mydb");
        assertEquals(2, group.size());
        assertEquals(1, proxyInstance.proxyTargets.size(), "two endpoints still share one alias");

        assertNext(proxyInstance, "mydb", "192.168.1.50");
        assertNext(proxyInstance, "mydb", "192.168.1.60");
        assertNext(proxyInstance, "mydb", "192.168.1.50");
        assertNext(proxyInstance, "mydb", "192.168.1.60");
    }

    @Test
    @DisplayName("每 5 秒的租约续期不能重置轮询游标（否则永远只选中第一台）")
    void leaseRefreshDoesNotResetRoundRobin() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();
        InetAddress first = InetAddress.getByName("192.168.1.50");
        InetAddress second = InetAddress.getByName("192.168.1.60");

        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, -1), first);
        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, -1), second);

        assertNext(proxyInstance, "mydb", "192.168.1.50");

        // 刷新第一台的租约：组对象被替换，但游标必须沿用
        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, -1), first);
        assertNext(proxyInstance, "mydb", "192.168.1.60");
        assertNext(proxyInstance, "mydb", "192.168.1.50");
    }

    @Test
    @DisplayName("同一台机器上的多个同 data 实例靠端口区分，是两台而不是一台")
    void sameHostDifferentPortsAreTwoEndpoints() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();
        InetAddress source = InetAddress.getByName("192.168.1.50");

        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, -1), source);
        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 6432, -1), source);

        assertEquals(2, proxyInstance.proxyTargets.get("mydb").size());
        assertNotNull(endpoint(proxyInstance, "mydb", "192.168.1.50", 5432));
        assertNotNull(endpoint(proxyInstance, "mydb", "192.168.1.50", 6432));
    }

    @Test
    @DisplayName("地址搬家/换端口：新 endpoint 加入，旧 endpoint 在租约到期后自然消失")
    void movedEndpointExpiresAfterLease() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();

        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, 8000),
                InetAddress.getByName("192.168.1.50"));
        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, 8000),
                InetAddress.getByName("192.168.1.60"));

        assertEquals(2, proxyInstance.proxyTargets.get("mydb").size(),
                "the old endpoint stays until its lease expires");

        endpoint(proxyInstance, "mydb", "192.168.1.50", 5432).leaseExpireAtMs =
                System.currentTimeMillis() - 1;
        proxyInstance.expireLeases();

        assertEquals(1, proxyInstance.proxyTargets.get("mydb").size());
        assertEquals("192.168.1.60", proxyInstance.proxyTargets.get("mydb").primary().host);
    }

    // ------------------------------------------------------------------ 管理面选路

    @Test
    @DisplayName("只有 portX>0 的 endpoint 参与管理面转发；portX=-1 时管理面没有入口")
    void managementTargetsRequirePortX() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();
        InetAddress source = InetAddress.getByName("192.168.1.50");

        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, 8000), source);
        assertEquals("http://192.168.1.50:8000", managementUrl(proxyInstance, "mydb"));

        // 同一台机器换成"管理端口未启用"：管理面必须立刻不可用
        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, -1), source);
        assertNull(managementUrl(proxyInstance, "mydb"));
        assertNull(webSocketManagementUrl(proxyInstance, "mydb"));
    }

    @Test
    @DisplayName("管理 HTTP 按请求轮询：每次 resolveManagementTarget 取下一台")
    void managementRequestsRoundRobin() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();

        // 排序按 host:port：192.168.1.50 在 192.168.1.60 之前
        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, 8000),
                InetAddress.getByName("192.168.1.60"));
        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, 9000),
                InetAddress.getByName("192.168.1.50"));

        assertEquals("http://192.168.1.50:9000", managementUrl(proxyInstance, "mydb"));

        // 续租会替换组对象，但管理面游标必须沿用，不能重置回第一台
        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, 9000),
                InetAddress.getByName("192.168.1.50"));

        assertEquals("http://192.168.1.60:8000", managementUrl(proxyInstance, "mydb"));
        assertEquals("http://192.168.1.50:9000", managementUrl(proxyInstance, "mydb"));
        assertEquals("http://192.168.1.60:8000", managementUrl(proxyInstance, "mydb"));
    }

    @Test
    @DisplayName("管理 HTTP 的候选列表：第一台按请求轮询，其余各台用于重试，跳过没有 portX 的 endpoint")
    void managementCandidatesRotateAndSkipDisabledPortX() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();
        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, 9000), InetAddress.getByName("192.168.1.50"));
        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, -1), InetAddress.getByName("192.168.1.55"));
        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, 8000), InetAddress.getByName("192.168.1.60"));

        assertEquals(List.of("http://192.168.1.50:9000", "http://192.168.1.60:8000"), candidateUrls(proxyInstance, "mydb"));
        assertEquals(List.of("http://192.168.1.60:8000", "http://192.168.1.50:9000"), candidateUrls(proxyInstance, "mydb"));
        assertEquals(List.of("http://192.168.1.50:9000", "http://192.168.1.60:8000"), candidateUrls(proxyInstance, "mydb"));

        // WebSocket 用自己的游标：上面三次 HTTP 不影响握手轮询的起点
        assertEquals(List.of("http://192.168.1.50:9000", "http://192.168.1.60:8000"),
                proxyInstance.resolveWebSocketTargets("mydb").stream().map(ProxyInstance.ManagementTarget::baseUrl).toList());
        assertEquals(List.of("http://192.168.1.60:8000", "http://192.168.1.50:9000"),
                proxyInstance.resolveWebSocketTargets("mydb").stream().map(ProxyInstance.ManagementTarget::baseUrl).toList());

        List<ProxyInstance.ManagementTarget> unknown = proxyInstance.resolveManagementTargets("nope");
        assertEquals(1, unknown.size());
        assertNull(unknown.get(0).baseUrl());
    }

    private static List<String> candidateUrls(ProxyInstance proxyInstance, String alias) {
        return proxyInstance.resolveManagementTargets(alias).stream()
                .map(ProxyInstance.ManagementTarget::baseUrl).toList();
    }

    @Test
    @DisplayName("管理轮询跳过没有启用 portX 的 endpoint")
    void managementRoundRobinSkipsDisabledPortX() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();

        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, -1),
                InetAddress.getByName("192.168.1.50"));
        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, 8000),
                InetAddress.getByName("192.168.1.60"));

        assertEquals("http://192.168.1.60:8000", managementUrl(proxyInstance, "mydb"));
        assertEquals("http://192.168.1.60:8000", managementUrl(proxyInstance, "mydb"));
    }

    @Test
    @DisplayName("WebSocket 按握手轮询：每次 resolveWebSocketTarget 取下一台")
    void webSocketHandshakesRoundRobin() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();

        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, 8000),
                InetAddress.getByName("192.168.1.60"));
        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, 9000),
                InetAddress.getByName("192.168.1.50"));

        assertEquals("http://192.168.1.50:9000", webSocketManagementUrl(proxyInstance, "mydb"));
        assertEquals("http://192.168.1.60:8000", webSocketManagementUrl(proxyInstance, "mydb"));
        assertEquals("http://192.168.1.50:9000", webSocketManagementUrl(proxyInstance, "mydb"));
    }

    @Test
    @DisplayName("管理面游标与数据面游标互相独立：管理请求不能推进 PG 连接轮询")
    void managementCursorIsIndependentFromDataCursor() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();

        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, 8000),
                InetAddress.getByName("192.168.1.50"));
        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, 8001),
                InetAddress.getByName("192.168.1.60"));

        // 数据面取第一台；管理 HTTP 与 WebSocket 各自从自己的 0 开始，都取排序第一台
        assertNext(proxyInstance, "mydb", "192.168.1.50");
        assertEquals("http://192.168.1.50:8000", managementUrl(proxyInstance, "mydb"));
        assertEquals("http://192.168.1.50:8000", webSocketManagementUrl(proxyInstance, "mydb"));

        // 数据面取第二台；管理 HTTP/WS 也都走到第二台，三套游标互不干扰
        assertNext(proxyInstance, "mydb", "192.168.1.60");
        assertEquals("http://192.168.1.60:8001", managementUrl(proxyInstance, "mydb"));
        assertEquals("http://192.168.1.60:8001", webSocketManagementUrl(proxyInstance, "mydb"));
    }

    @Test
    @DisplayName("代理自身没启用管理端口时，登记与摘除都不应因缺少管理面而 NPE")
    void toleratesMissingManagementPlane() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();
        assertNull(proxyInstance.proxyInstanceX);

        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, 8000),
                InetAddress.getByName("192.168.1.50"));
        proxyInstance.removeAnnouncement("mydb", "test");

        assertNull(proxyInstance.lookupTarget("mydb"));
        assertNull(managementUrl(proxyInstance, "mydb"));
    }

    // ------------------------------------------------------------------ BYE

    @Test
    @DisplayName("BYE 只摘除报文指定的那一台，兄弟节点继续服务")
    void byeRemovesOnlyThatEndpoint() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();
        InetAddress first = InetAddress.getByName("192.168.1.50");
        InetAddress second = InetAddress.getByName("192.168.1.60");

        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, -1), first);
        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, -1), second);

        proxyInstance.applyBye(Announcement.bye("mydb", "mydb", "192.168.1.50", 5432, 2), first);

        assertEquals(1, proxyInstance.proxyTargets.get("mydb").size());
        assertNull(proxyInstance.proxyTargets.get("mydb").find("192.168.1.50", 5432));
        assertNotNull(proxyInstance.proxyTargets.get("mydb").find("192.168.1.60", 5432));
    }

    @Test
    @DisplayName("BYE 优先按数据报源地址匹配：自报 host 与源地址不一致时也能摘对")
    void byeMatchesDatagramSourceFirst() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();
        InetAddress source = InetAddress.getByName("192.168.1.50");

        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, -1), source);
        // 报文自报 10.9.9.9，但真正收到它的源地址是 192.168.1.50
        proxyInstance.applyBye(Announcement.bye("mydb", "mydb", "10.9.9.9", 5432, 2), source);

        assertNull(proxyInstance.lookupTarget("mydb"));
    }

    @Test
    @DisplayName("BYE 源地址匹配不上时回退到自报 host（多网卡场景）")
    void byeFallsBackToAdvertisedHost() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();

        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, -1),
                InetAddress.getByName("192.168.1.50"));
        proxyInstance.applyBye(Announcement.bye("mydb", "mydb", "192.168.1.50", 5432, 2),
                InetAddress.getByName("192.168.1.99"));

        assertNull(proxyInstance.lookupTarget("mydb"));
    }

    @Test
    @DisplayName("最后一台后端 BYE 后别名整体消失")
    void byeRemovesAliasWhenLastEndpointGone() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();
        InetAddress source = InetAddress.getByName("192.168.1.50");

        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, -1), source);
        proxyInstance.applyBye(Announcement.bye("mydb", "mydb", "192.168.1.50", 5432, 2), source);

        assertNull(proxyInstance.proxyTargets.get("mydb"));
        assertNull(proxyInstance.lookupTarget("mydb"));
    }

    @Test
    @DisplayName("重复/未知 endpoint 的 BYE 是安全的：不能抛异常，也不能改状态")
    void byeForUnknownEndpointIsIgnored() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();
        InetAddress source = InetAddress.getByName("192.168.1.50");

        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, -1), source);
        proxyInstance.applyBye(Announcement.bye("mydb", "mydb", "192.168.1.50", 6432, 2), source);
        proxyInstance.applyBye(Announcement.bye("never-seen", "never-seen", "192.168.1.50", 5432, 2), source);

        assertEquals(1, proxyInstance.proxyTargets.get("mydb").size());
        assertNull(proxyInstance.proxyTargets.get("never-seen"));
    }

    // ------------------------------------------------------------------ 租约

    @Test
    @DisplayName("租约到期后条目被摘除：这是 dbserver 被强杀后唯一能自动清理的路径")
    void expiredLeaseIsRemoved() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();
        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, 8000),
                InetAddress.getByName("192.168.1.50"));

        // 还没到期：不能动
        proxyInstance.expireLeases();
        assertNotNull(proxyInstance.lookupTarget("mydb"));

        // 把租约拨到过去，模拟"连续多个通告周期都没收到"
        endpoint(proxyInstance, "mydb", "192.168.1.50", 5432).leaseExpireAtMs =
                System.currentTimeMillis() - 1;
        proxyInstance.expireLeases();

        assertNull(proxyInstance.lookupTarget("mydb"));
    }

    @Test
    @DisplayName("一台后端租约到期不影响同别名下的另一台")
    void expiredLeaseRemovesOnlyThatBackend() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();

        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, -1),
                InetAddress.getByName("192.168.1.50"));
        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, -1),
                InetAddress.getByName("192.168.1.60"));

        endpoint(proxyInstance, "mydb", "192.168.1.50", 5432).leaseExpireAtMs =
                System.currentTimeMillis() - 1;
        proxyInstance.expireLeases();

        assertEquals(1, proxyInstance.proxyTargets.get("mydb").size());
        assertEquals("192.168.1.60", proxyInstance.proxyTargets.get("mydb").primary().host);
        assertNext(proxyInstance, "mydb", "192.168.1.60");
        assertNext(proxyInstance, "mydb", "192.168.1.60");
    }

    @Test
    @DisplayName("无租约的条目（lease=0）不会被过期扫描摘除")
    void leaseFreeEntryNeverExpires() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();

        // 组播发现的条目一定带租约；lease=0 是留给直接写入 proxyTargets 的调用方
        // （插件、将来的管理接口）的约定，否则它们放进去的目标会在 15 秒后被静默摘掉
        PostgresProxyTarget byHand = new PostgresProxyTarget();
        byHand.createdDateTime = LocalDateTime.now();
        byHand.lastActivatedTIme = LocalDateTime.now();
        byHand.host = "127.0.0.1";
        byHand.port = 5432;
        byHand.portX = -1;
        byHand.database = "byHand";
        byHand.leaseExpireAtMs = 0;
        proxyInstance.proxyTargets.put("byHand", ProxyTargetGroup.of(List.of(byHand)));

        for (int i = 0; i < 3; i++) {
            proxyInstance.expireLeases();
        }
        assertNotNull(proxyInstance.lookupTarget("byHand"));
    }

    @Test
    @DisplayName("组播条目与无租约条目可以共存，过期扫描只清带租约且已到期的那一个")
    void expiryLeavesLeaseFreeEntriesAlone() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();

        PostgresProxyTarget byHand = new PostgresProxyTarget();
        byHand.createdDateTime = LocalDateTime.now();
        byHand.lastActivatedTIme = LocalDateTime.now();
        byHand.host = "127.0.0.1";
        byHand.port = 5432;
        byHand.portX = -1;
        byHand.database = "byHand";
        byHand.leaseExpireAtMs = 0;
        proxyInstance.proxyTargets.put("byHand", ProxyTargetGroup.of(List.of(byHand)));

        proxyInstance.applyAnnouncement(hello("discovered", "10.9.9.9", 5432, -1),
                InetAddress.getByName("192.168.1.50"));
        endpoint(proxyInstance, "discovered", "192.168.1.50", 5432).leaseExpireAtMs =
                System.currentTimeMillis() - 1;
        proxyInstance.expireLeases();

        assertNotNull(proxyInstance.lookupTarget("byHand"));
        assertNull(proxyInstance.lookupTarget("discovered"));
    }

    @Test
    @DisplayName("摘除不存在的别名/endpoint 是安全的：BYE 可能重复到达或晚于过期扫描")
    void removingUnknownAliasIsSafe() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();
        proxyInstance.removeAnnouncement("never-seen", "BYE");
        proxyInstance.removeAnnouncement(null, "BYE");
        proxyInstance.removeEndpoint(null, "127.0.0.1", 5432, "BYE");
        proxyInstance.removeEndpoint("never-seen", "127.0.0.1", 5432, "BYE");
        proxyInstance.removeEndpointsByHost("never-seen", "127.0.0.1", "BYE");
        assertEquals(0, proxyInstance.proxyTargets.size());
    }

    @Test
    @DisplayName("lookupTarget 返回代表 endpoint，未登记时返回 null")
    void lookupTargetReturnsPrimaryForUnknownAlias() throws Exception {
        ProxyInstance proxyInstance = newProxyInstance();
        assertNull(proxyInstance.lookupTarget("nope"));
        proxyInstance.applyAnnouncement(hello("mydb", "10.9.9.9", 5432, -1),
                InetAddress.getByName("192.168.1.50"));
        assertSame(proxyInstance.proxyTargets.get("mydb").primary(),
                proxyInstance.lookupTarget("mydb"));
    }
}
