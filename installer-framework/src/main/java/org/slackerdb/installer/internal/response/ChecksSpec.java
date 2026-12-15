package org.slackerdb.installer.internal.response;

import java.util.LinkedHashMap;
import java.util.Map;

/** 检查项豁免：{@code checks.override.<检查 id>: ignore}，只对 WARN 级有效。 */
public class ChecksSpec {

    public static final String IGNORE = "ignore";

    private Map<String, String> override = new LinkedHashMap<>();

    public Map<String, String> getOverride() {
        return override;
    }

    public void setOverride(Map<String, String> override) {
        this.override = override == null ? new LinkedHashMap<>() : override;
    }

    public boolean isIgnored(String checkId) {
        return override != null && IGNORE.equalsIgnoreCase(override.get(checkId));
    }
}
