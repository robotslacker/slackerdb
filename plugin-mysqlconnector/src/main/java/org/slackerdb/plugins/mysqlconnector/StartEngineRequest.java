package org.slackerdb.plugins.mysqlconnector;

import java.util.List;
import java.util.ArrayList;

public class StartEngineRequest
{
    String syncer_type;
    String syncer_name;
    String rule_name;
    String rule_source;
    String rule_pattern; // 实际上是source_pattern
    boolean auto;
    String offset_data;
    String status;

    // 存储同一个syncer的所有规则
    List<RuleInfo> rules = new ArrayList<>();

    public static class RuleInfo {
        public String rule_name;
        public String source_pattern;
        public String target_pattern;
        public String offset_data;
        public String status;
        public boolean enabled;
    }
};
