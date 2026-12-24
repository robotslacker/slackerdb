package org.slackerdb.dbinstall;

import org.junit.jupiter.api.Test;
import org.slackerdb.dbinstall.config.DeskProfiles;
import org.slackerdb.dbinstall.config.KvEditor;
import org.slackerdb.dbinstall.model.Instance;
import org.slackerdb.dbinstall.model.NodeLayout;
import org.slackerdb.dbinstall.model.ParamDef;
import org.slackerdb.dbinstall.model.Parameters;
import org.slackerdb.dbinstall.model.SharedSettings;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 配置文件处理的单元测试。 */
class ConfigTest {

    /** 加载产品的消息文件（instance.yaml 的说明文字等来自它）。 */
    @org.junit.jupiter.api.BeforeAll
    static void loadMessages() {
        org.slackerdb.installer.InstallerApp.create(DbInstallApp.class);
    }

    @Test
    void kvEditorKeepsCommentsAndOtherKeys() {
        String in = "# head\nport=1\n\n# keep\nx=2\nport=dup\n";
        Map<String, String> ch = new LinkedHashMap<>();
        ch.put("port", "3");
        ch.put("x", null);
        ch.put("new", "4");
        assertEquals("# head\nport=3\n\n# keep\nnew=4\n", KvEditor.apply(in, ch));
        assertEquals(Map.of("port", "dup", "x", "2"), KvEditor.parse(in));
    }

    @Test
    void deskProfilesKeepUserEntries() {
        String existing = """
                {"version":3,"language":"en","lastAlias":"old","profiles":[
                  {"alias":"mine","host":"10.0.0.9","databasePort":5000,"database":"x"},
                  {"alias":"old","host":"127.0.0.1","databasePort":4309,"database":"old"},
                  {"alias":"sales","host":"127.0.0.1","databasePort":1,"database":"sales"}]}
                """;
        Map<String, String> v = new HashMap<>(Map.of(Keys.DB_NAME, "sales", Keys.DB_TYPE, "standalone",
                Keys.SERVER_PORT, "4309", Keys.SERVER_PORTX, "4310"));
        Instance sales = Instance.fromVars(v::get, Parameters.defaults());
        String out = DeskProfiles.sync(existing, List.of(sales), List.of("old"));
        assertTrue(out.contains("\"alias\" : \"mine\""), out);
        assertFalse(out.contains("\"old\""), out);
        assertTrue(out.contains("\"databasePort\" : 4309") && out.contains("\"managementPort\" : 4310"), out);
        assertTrue(out.contains("\"language\" : \"en\""), out);
        assertFalse(DeskProfiles.isValid("{broken"));
    }

    @Test
    void s3EnvironmentAndMetadata() {
        SharedSettings s = new SharedSettings("s3", "s3://b/p", "https://s3.local:9443", "eu-1", "ak", "sk",
                MetaType.POSTGRES, "postgres:dbname=l host=h?user=u", "pw", null, null);
        Map<String, String> env = s.storageEnv();
        assertEquals("s3.local:9443", env.get("DUCKDB_S3_ENDPOINT"));
        assertEquals("true", env.get("DUCKDB_S3_USE_SSL"));
        assertEquals("eu-1", env.get("AWS_REGION"));
        assertEquals("postgres:dbname=l host=h?user=u&password=pw", s.ducklakeMeta("sales", 0));
        assertEquals("s3://b/p/sales/", s.ducklakePath("sales"));
        SharedSettings fs = new SharedSettings("fs", "/mnt/lake/", null, null, null, null, MetaType.QUACK, "quack:m:1", null, null, null);
        assertTrue(fs.storageEnv().isEmpty());
        assertEquals("quack:m:1", fs.ducklakeMeta("sales", 0));
    }

    private static SharedSettings settings(String storage, String path, String endpoint, String region, MetaType type,
                                           String metaPath) {
        return new SharedSettings(storage, path, endpoint, region, null, null, type, null, null, metaPath, "tok");
    }

    @Test
    void fileAndMoraineMetadata() {
        SharedSettings m = settings("s3", "s3://b/p", "http://minio:9000/", null, MetaType.MORAINE, null);
        assertEquals("moraine:s3://b/p/_moraine/hr/catalog?rest_port=4311", m.ducklakeMeta("hr", 4311));
        assertEquals("us-east-1:http://minio:9000/b/p/hr/", m.ducklakePath("hr"));
        assertEquals("tok", m.serverEnv().get("SLACKERDB_CLUSTER_REST_TOKEN"));
        assertEquals("eu-1:https://s3.local/b/p/hr/",
                settings("s3", "s3://b/p", "s3.local", "eu-1", MetaType.MORAINE, null).ducklakePath("hr"));
        assertEquals("eu-1:s3://b/p/hr/", settings("s3", "s3://b/p", "", "eu-1", MetaType.MORAINE, null).ducklakePath("hr"));
        SharedSettings fs = settings("fs", "/lake", null, null, MetaType.MORAINE, "/meta");
        assertEquals("moraine:/meta/hr/catalog?rest_port=1", fs.ducklakeMeta("hr", 1));
        assertEquals("/lake/hr/", fs.ducklakePath("hr"));
        SharedSettings sqlite = settings("fs", "/lake", null, null, MetaType.SQLITE, "/meta");
        assertEquals("sqlite:/meta/hr/catalog.sqlite", sqlite.ducklakeMeta("hr", 0));
        assertEquals("/meta/hr/catalog.ducklake", settings("fs", "/lake", null, null, MetaType.DUCKDB, "/meta/").ducklakeMeta("hr", 0));
        assertEquals("sqlite:D:\\meta\\hr\\catalog.sqlite",
                settings("s3", "s3://b/p", null, null, MetaType.SQLITE, "D:\\meta").ducklakeMeta("hr", 0));
        assertFalse(sqlite.serverEnv().containsKey("SLACKERDB_CLUSTER_REST_TOKEN"));
    }

    /** 支持类型切换之前的响应文件没有 shared.metadata.type：按连接串判断。 */
    @Test
    void metadataTypeOfOldResponseFiles() {
        assertEquals(MetaType.POSTGRES, SharedSettings.fromVars(Map.of(Keys.META_URL, "postgres:dbname=x")::get).metaType());
        assertEquals(MetaType.QUACK, SharedSettings.fromVars(Map.of(Keys.META_URL, "quack:h:1")::get).metaType());
        assertEquals(MetaType.MORAINE, SharedSettings.fromVars(Map.<String, String>of()::get).metaType());
    }

    @Test
    void metadataTypeInDefinition() {
        Map<String, String> v = new HashMap<>(Map.of(Keys.DB_NAME, "hr", Keys.DB_TYPE, "cluster-lake",
                Keys.SERVER_PORT, "5000", Keys.SERVER_PORTX, "5001", Keys.SERVER_REST_PORT, "5009"));
        Instance moraine = Instance.parse(Instance.fromVars(v::get, Parameters.defaults()).render());
        assertEquals(MetaType.MORAINE, moraine.metadataType());
        assertEquals(List.of(5000, 5001, 5009), moraine.ports());
        assertEquals(null, moraine.metadataSchema());
        v.put(Keys.META_TYPE, "postgres");
        Instance pg = Instance.fromVars(v::get, Parameters.defaults());
        assertEquals("hr", pg.metadataSchema());
        assertEquals(0, pg.restPort());
        // 旧版本创建的 instance.yaml 没有类型
        Instance old = Instance.parse(pg.render().replace("metadataType: postgres\n", ""));
        assertEquals(null, old.metadataType());
        assertTrue(old.sameDefinition(pg) && pg.sameDefinition(old));
        assertTrue(old.sameMetadataType(MetaType.QUACK));
        assertFalse(old.sameMetadataType(MetaType.MORAINE));
        assertFalse(moraine.sameDefinition(pg));
        assertFalse(pg.sameMetadataType(MetaType.QUACK));
    }

    @Test
    void instanceRoundTrip() {
        Map<String, String> v = new HashMap<>(Map.of(Keys.DB_NAME, "hr", Keys.DB_TYPE, "cluster-lake",
                Keys.SERVER_PORT, "5000", Keys.SERVER_PORTX, "5001", Keys.PARAMS + "threads", "4",
                Keys.PROXY_ENABLED, "true", Keys.PROXY_PORT, "5002", Keys.PROXY_PORTX, "5003"));
        v.put(Keys.META_TYPE, "quack");
        Instance i = Instance.fromVars(v::get, Parameters.defaults());
        Instance back = Instance.parse(i.render());
        assertTrue(i.sameDefinition(back));
        assertEquals("239.255.66.66:5000", back.discovery());
        assertEquals(List.of(5000, 5001, 5002, 5003), back.ports());
        assertThrows(IllegalArgumentException.class, () -> Instance.parse("name: Bad\ntype: standalone\n"));
    }

    @Test
    void everyParameterHasHelpInBothLanguages() throws Exception {
        for (String bundle : List.of("i18n/messages.properties", "i18n/messages_en.properties")) {
            java.util.Properties props = new java.util.Properties();
            try (var in = getClass().getClassLoader().getResourceAsStream(bundle)) {
                props.load(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8));
            }
            for (ParamDef p : Parameters.defaults().all()) {
                assertTrue(props.containsKey("param." + p.key() + ".help"), bundle + ": " + p.key());
            }
        }
        assertThrows(IllegalStateException.class, () -> Parameters.parse("parameters:\n  - key: x\n    type: float\n"));
    }

    @Test
    void nodeLayoutPaths() {
        // 真实 Windows：框架给的 C:/ 路径换成 \
        assertEquals("C:\\slackerdb\\databases\\sales\\dbserver.conf",
                new NodeLayout("C:/slackerdb/", true).serverConf("sales"));
        assertEquals("\\\\srv\\share\\x\\jdk\\bin\\java.exe", new NodeLayout("//srv/share/x", true).java());
        assertEquals("D:\\data", new NodeLayout("C:/x", true).nativePath("D:/data"));
        // 本机模拟 Windows：POSIX 路径保持原样（回归：曾变成 \tmp\x，在当前目录下生成怪文件）
        assertEquals("/tmp/x/node/dbdesk.env", new NodeLayout("/tmp/x", true).deskEnv());
        assertEquals("/tmp/data", new NodeLayout("/tmp/x", true).nativePath("/tmp/data"));
        // Linux：一律 /
        assertEquals("/opt/slackerdb/jdk/bin/java", new NodeLayout("/opt/slackerdb", false).java());
        assertEquals("/data/a", new NodeLayout("/opt/slackerdb", false).nativePath("\\data\\a"));
    }
}
