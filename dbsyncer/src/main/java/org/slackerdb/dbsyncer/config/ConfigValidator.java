package org.slackerdb.dbsyncer.config;

import org.slackerdb.dbsyncer.DbSyncerConfigException;
import org.slackerdb.dbsyncer.target.TablePattern;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 跨对象校验：唯一性、引用、命名、类型与策略冲突。
 */
public final class ConfigValidator {

    private static final Pattern JOB_NAME = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern PG_OBJECT = Pattern.compile("[a-z0-9_]{1,63}");
    private static final Pattern TARGET_IDENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_$]{0,127}");

    private ConfigValidator() {
    }

    public static void validate(SyncConfig config) throws DbSyncerConfigException {
        if (config.version != 1) {
            throw new DbSyncerConfigException("$.version", "only version 1 is supported, got " + config.version);
        }
        if (config.targets.isEmpty()) {
            throw new DbSyncerConfigException("$.targets", "at least one target is required");
        }

        Set<String> jobNames = new HashSet<>();
        for (int i = 0; i < config.jobs.size(); i++) {
            SyncConfig.JobConfig job = config.jobs.get(i);
            String path = "$.jobs[" + i + "]";
            if (!JOB_NAME.matcher(job.name).matches()) {
                throw new DbSyncerConfigException(path + ".name",
                        "must match [A-Za-z0-9_-]{1,64}: " + job.name);
            }
            if (!jobNames.add(job.name)) {
                throw new DbSyncerConfigException(path + ".name", "duplicate job name [" + job.name + "]");
            }
            if (!config.connections.containsKey(job.source)) {
                throw new DbSyncerConfigException(path + ".source", "unknown connection [" + job.source + "]");
            }
            if (!config.targets.containsKey(job.target)) {
                throw new DbSyncerConfigException(path + ".target", "unknown target [" + job.target + "]");
            }
            SyncConfig.ConnectionConfig connection = config.connections.get(job.source);
            SyncConfig.TargetConfig target = config.targets.get(job.target);
            if (connection.type == SyncConfig.SourceType.POSTGRES
                    && !connection.binlog.specified.isEmpty()) {
                throw new DbSyncerConfigException(path + ".source",
                        "binlog options only apply to MySQL connections");
            }
            if (connection.type == SyncConfig.SourceType.MYSQL
                    && !connection.replication.specified.isEmpty()) {
                throw new DbSyncerConfigException(path + ".source",
                        "replication options only apply to PostgreSQL connections");
            }
            if (target.schema == null || target.schema.isBlank()) {
                throw new DbSyncerConfigException(path + ".target",
                        "target [" + job.target + "] must define schema");
            }
            if (!TARGET_IDENT.matcher(target.schema).matches()) {
                throw new DbSyncerConfigException("$.targets." + job.target + ".schema",
                        "invalid DuckDB identifier: " + target.schema);
            }
            if (job.tables == null || job.tables.include.isEmpty()) {
                throw new DbSyncerConfigException(path + ".tables.include", "at least one include rule is required");
            }
            if (connection.type == SyncConfig.SourceType.POSTGRES) {
                validatePgJob(job, path);
            } else {
                validateMySqlJob(job, path);
            }
            validateTableRules(job, path);
        }

        validateTargetTableOwnership(config);
    }

    private static void validatePgJob(SyncConfig.JobConfig job, String path) throws DbSyncerConfigException {
        if (!job.binlog.specified.isEmpty()) {
            throw new DbSyncerConfigException(path + ".binlog", "binlog options only apply to MySQL sources");
        }
        validatePgObject(job.replication.publication, path + ".replication.publication");
        validatePgObject(job.replication.slot, path + ".replication.slot");
    }

    private static void validateMySqlJob(SyncConfig.JobConfig job, String path) throws DbSyncerConfigException {
        if (!job.replication.specified.isEmpty()) {
            throw new DbSyncerConfigException(path + ".replication",
                    "replication options only apply to PostgreSQL sources");
        }
        if (job.conflict.strategy == SyncConfig.ConflictStrategy.APPEND
                && job.mode == SyncConfig.JobMode.SNAPSHOT) {
            throw new DbSyncerConfigException(path + ".conflict.strategy",
                    "append is meaningless for snapshot-only jobs");
        }
    }

    private static void validatePgObject(String value, String path) throws DbSyncerConfigException {
        if (value != null && !value.isBlank() && !PG_OBJECT.matcher(value).matches()) {
            throw new DbSyncerConfigException(path, "must match [a-z0-9_]{1,63}: " + value);
        }
    }

    private static void validateTableRules(SyncConfig.JobConfig job, String path)
            throws DbSyncerConfigException {
        for (int i = 0; i < job.tables.include.size(); i++) {
            SyncConfig.TableRule rule = job.tables.include.get(i);
            String rulePath = path + ".tables.include[" + i + "]";
            if (rule.match == null || rule.match.isBlank()) {
                throw new DbSyncerConfigException(rulePath + ".match", "match is required");
            }
            try {
                TablePattern.compile(rule.match, job.tables.caseSensitive);
            } catch (IllegalArgumentException e) {
                throw new DbSyncerConfigException(rulePath + ".match",
                        "invalid table pattern: " + e.getMessage());
            }
            if (rule.target != null && !rule.target.isBlank()
                    && !rule.target.contains("{") && !rule.target.contains("$")
                    && !TARGET_IDENT.matcher(rule.target).matches()) {
                throw new DbSyncerConfigException(rulePath + ".target",
                        "invalid DuckDB identifier: " + rule.target);
            }
            for (String column : rule.primaryKey) {
                if (column == null || column.isBlank()) {
                    throw new DbSyncerConfigException(rulePath + ".primaryKey", "column name must not be blank");
                }
            }
            for (String column : rule.columns.exclude) {
                if (rule.primaryKey.stream().anyMatch(pk -> pk.equalsIgnoreCase(column))) {
                    throw new DbSyncerConfigException(rulePath + ".columns.exclude",
                            "primary key column [" + column + "] cannot be excluded");
                }
            }
            for (String type : rule.columns.types.values()) {
                if (type == null || type.isBlank() || !type.matches("[A-Za-z0-9_(),\\s\\[\\]<>'\"]+")) {
                    throw new DbSyncerConfigException(rulePath + ".columns.types",
                            "invalid DuckDB type override: " + type);
                }
            }
        }
        for (String exclude : job.tables.exclude) {
            if (exclude == null || exclude.isBlank()) {
                throw new DbSyncerConfigException(path + ".tables.exclude", "exclude pattern must not be blank");
            }
        }
    }

    private static void validateTargetTableOwnership(SyncConfig config) throws DbSyncerConfigException {
        Set<String> claimed = new HashSet<>();
        for (int i = 0; i < config.jobs.size(); i++) {
            SyncConfig.JobConfig job = config.jobs.get(i);
            SyncConfig.TargetConfig target = config.targets.get(job.target);
            for (int j = 0; j < job.tables.include.size(); j++) {
                SyncConfig.TableRule rule = job.tables.include.get(j);
                if (rule.target == null || rule.target.isBlank()
                        || rule.target.contains("{") || rule.target.contains("$")) {
                    continue;
                }
                String key = target.schema.toLowerCase(Locale.ROOT) + "." + rule.target.toLowerCase(Locale.ROOT);
                if (!claimed.add(key)) {
                    throw new DbSyncerConfigException("$.jobs[" + i + "].tables.include[" + j + "].target",
                            "target table [" + key + "] is already claimed by another job");
                }
            }
        }
    }
}
