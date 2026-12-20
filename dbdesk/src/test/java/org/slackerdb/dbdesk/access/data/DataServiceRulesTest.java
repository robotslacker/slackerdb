package org.slackerdb.dbdesk.access.data;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 表单校验必须与 dbserver 注册接口一致，参数识别与调用示例要能直接用。 */
class DataServiceRulesTest {

    @Test
    void snapshotLimitMatchesServerSyntax() {
        assertNull(DataServiceRules.checkSnapshotLimit(""));
        assertNull(DataServiceRules.checkSnapshotLimit("0"));
        assertNull(DataServiceRules.checkSnapshotLimit("45 seconds"));
        assertNull(DataServiceRules.checkSnapshotLimit("1 hour 30 minutes"));
        assertNull(DataServiceRules.checkSnapshotLimit("30minutes"));
        // 旧提示写的 "5m" 在服务端过去被静默当成 0
        assertNotNull(DataServiceRules.checkSnapshotLimit("5m"));
        assertNotNull(DataServiceRules.checkSnapshotLimit("30"));
        assertNotNull(DataServiceRules.checkSnapshotLimit("1 day"));
    }

    @Test
    void namesThatBreakTheCallPathAreRejected() {
        assertNull(DataServiceRules.checkName("orders by day"));
        assertNotNull(DataServiceRules.checkName("a/b"));
        assertNotNull(DataServiceRules.checkName("a?b"));
        assertNotNull(DataServiceRules.checkName(" "));
        assertNotNull(DataServiceRules.checkVersion("1#2"));
        assertNotNull(DataServiceRules.checkCategory("x:y"));
        assertNull(DataServiceRules.checkCategory(""));
        assertNull(DataServiceRules.checkMaxExecutionTime("0"));
        assertNotNull(DataServiceRules.checkMaxExecutionTime("-1"));
        assertNotNull(DataServiceRules.checkMaxExecutionTime("1.5"));
    }

    @Test
    void detectedParametersKeepExistingDefaults() {
        String sql = "select * from t where a = ${a} and b = '${b}' and a2 = ${a}";
        assertEquals(List.of("a", "b"), DataServiceRules.placeholders(sql));
        String merged = DataServiceRules.mergeDetectedParameters(sql, "[{\"name\":\"b\",\"defaultValue\":\"x\"}]");
        assertTrue(merged.indexOf("\"b\"") < merged.indexOf("\"a\""), merged);
        assertTrue(merged.contains("\"defaultValue\" : \"x\""), merged);
        assertEquals("", DataServiceRules.mergeDetectedParameters("select 1", ""));
        assertThrows(IllegalArgumentException.class, () -> DataServiceRules.mergeDetectedParameters(sql, "{}"));
    }

    @Test
    void callParametersAndCurl() {
        DataServiceDefinition get = new DataServiceDefinition("orders by day", "1.0", null, "GET",
                "select ${top}", null, null, null, null, null,
                List.of(new DataServiceDefinition.Parameter("top", "5"),
                        new DataServiceDefinition.Parameter("extra", null)));
        Map<String, String> declared = DataServiceRules.callParameters(get);
        assertEquals(List.of("top", "extra"), List.copyOf(declared.keySet()));
        assertEquals("5", declared.get("top"));

        Map<String, String> values = new LinkedHashMap<>();
        values.put("top", "it's");
        values.put("extra", "");
        assertEquals("curl -s -H 'snapshotLimit: 0' 'http://h:8080/api/1.0/orders%20by%20day?top=it%27s'",
                DataServiceRules.curl("http://h:8080/", get, values, true));

        DataServiceDefinition post = new DataServiceDefinition("echo", "2", null, "POST", "select '${who}'",
                null, null, null, null, null, List.of());
        assertEquals("curl -s -X POST -H 'Content-Type: application/json' -d '{\"who\":\"o'\\''k\"}' 'http://h/api/2/echo'",
                DataServiceRules.curl("http://h", post, Map.of("who", "o'k"), false));
    }

    @Test
    void callPathEncodesSegments() {
        assertEquals("/api/1.0/a%20b", ApiForwarder.callPath("1.0", "a b"));
        assertEquals("/api/v%2B1/%E8%AE%A2%E5%8D%95", ApiForwarder.callPath("v+1", "订单"));
    }
}
