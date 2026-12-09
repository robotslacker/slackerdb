package org.slackerdb.dbdesk.access.data;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServicePreviewTest {

    private static ServicePreview.Result parse(int status, String body, int max) {
        return ServicePreview.parse(status, body.getBytes(StandardCharsets.UTF_8), max, 3);
    }

    @Test
    void parsesColumnsAndLimitsRows() {
        ServicePreview.Result r = parse(200, """
                {"retCode":0,"retMsg":"ok","data":{"columnNames":["region","amount","d"],
                 "columnTypes":["VARCHAR","DECIMAL(10,2)","DATE"],
                 "dataset":[["East",12.5,"2026-01-01"],["West",null,"2026-01-02"],["North",3,"2026-01-03"]]}}
                """, 2);
        assertTrue(r.ok());
        assertEquals(List.of("region", "amount", "d"), r.columns());
        assertEquals("DECIMAL(10,2)", r.types().get(1));
        assertEquals(3, r.totalRows());
        assertEquals(2, r.rows().size());
        assertEquals(Arrays.asList("West", null, "2026-01-02"), r.rows().get(1));
        assertEquals(12.5, ((Number) r.rows().get(0).get(1)).doubleValue());
    }

    @Test
    void reportsServerAndTransportErrors() {
        ServicePreview.Result r = parse(500, "{\"retCode\":-1,\"retMsg\":\"Catalog Error: no table x\"}", 20);
        assertFalse(r.ok());
        assertEquals("Catalog Error: no table x", r.error());
        assertEquals("HTTP 502", parse(502, "<html>bad gateway</html>", 20).error());
        assertEquals("HTTP 404", parse(404, "{\"retCode\":404}", 20).error());
    }
}
