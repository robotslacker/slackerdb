package org.slackerdb.plugins.mysqlconnector;

public class StartEngineRequest
{
    String syncer_type;
    String rule_name;
    String rule_source;
    String rule_pattern;
    boolean auto;
    String offset_data;
    String status;
};
