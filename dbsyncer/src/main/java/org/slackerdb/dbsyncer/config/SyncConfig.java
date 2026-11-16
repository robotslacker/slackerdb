package org.slackerdb.dbsyncer.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * dbsyncer.yml 的完整模型。
 *
 * <p>这里刻意使用 public 字段 + 手写绑定器：YAML 的键就是对外契约，绑定器可以做到
 * "未知键报错 + 带路径的错误信息"，比反射/注解绑定更可控。</p>
 */
public final class SyncConfig {

    /** 当前只接受 1。 */
    public int version = 1;

    public Defaults defaults = new Defaults();

    public Map<String, ConnectionConfig> connections = new LinkedHashMap<>();

    public Map<String, TargetConfig> targets = new LinkedHashMap<>();

    public List<JobConfig> jobs = new ArrayList<>();

    /** 全局默认。 */
    public static final class Defaults {
        public BatchConfig batch = new BatchConfig();
        public ReconnectConfig reconnect = new ReconnectConfig();
        public SnapshotConfig snapshot = new SnapshotConfig();
    }

    public static final class BatchConfig {
        public int maxRows = 2000;
    }

    public static final class ReconnectConfig {
        public int maxAttempts = 10;
        public long intervalMs = 3000;
    }

    public static final class SnapshotConfig {
        public SnapshotMode mode = SnapshotMode.REPLACE;
        public int fetchSize = 10_000;

        public SnapshotConfig copy() {
            SnapshotConfig copy = new SnapshotConfig();
            copy.mode = mode;
            copy.fetchSize = fetchSize;
            return copy;
        }
    }

    public static final class TargetConfig {
        /** 必填、无默认值。 */
        public String schema;
        public boolean createSchema = true;
        public boolean createTable = true;
        public ConflictStrategy conflict = ConflictStrategy.UPSERT;
        public boolean includeMetadata = false;
        public MissingRowPolicy updateMissingRow = MissingRowPolicy.FETCH_SOURCE;
    }

    public static final class ConnectionConfig {
        public SourceType type;
        public String url;
        public String username;
        public String password;
        public Map<String, String> properties = new LinkedHashMap<>();
        public ReplicationConfig replication = new ReplicationConfig();
        public BinlogConfig binlog = new BinlogConfig();
    }

    /** PG 复制参数；connection 级给默认，job 级覆盖 publication/slot。 */
    public static final class ReplicationConfig {
        public final java.util.Set<String> specified = new java.util.LinkedHashSet<>();
        public String publication;
        public String slot;
        public long statusIntervalMs = 10_000;
    }

    public static final class BinlogConfig {
        public final java.util.Set<String> specified = new java.util.LinkedHashSet<>();
        public Long serverId;
        public boolean snapshotLock = true;
        public long heartbeatIntervalMs = 30_000;
        public boolean allowPartialRowImage = false;
    }

    public static final class TablesConfig {
        public List<TableRule> include = new ArrayList<>();
        public List<String> exclude = new ArrayList<>();
        public boolean caseSensitive = false;
    }

    public static final class TableRule {
        public String match;
        public String target;
        public List<String> primaryKey = new ArrayList<>();
        public ColumnRule columns = new ColumnRule();
        /** 覆盖该表的冲突策略；null 表示继承。 */
        public ConflictStrategy conflict;
    }

    public static final class ColumnRule {
        public List<String> include = new ArrayList<>();
        public List<String> exclude = new ArrayList<>();
        public Map<String, String> rename = new LinkedHashMap<>();
        public Map<String, String> constants = new LinkedHashMap<>();
        public Map<String, String> types = new LinkedHashMap<>();
    }

    public static final class ConflictConfig {
        /** null = 继承 target。 */
        public ConflictStrategy strategy;
    }

    public static final class JobConfig {
        public String name;
        public String description;
        public String source;
        public String target;
        public JobMode mode = JobMode.SNAPSHOT_CDC;
        public boolean autoStart = true;
        public ReplicationConfig replication = new ReplicationConfig();
        public BinlogConfig binlog = new BinlogConfig();
        public TablesConfig tables = new TablesConfig();
        public ConflictConfig conflict = new ConflictConfig();
        /** null = 继承 defaults。 */
        public SnapshotConfig snapshot;
        public List<String> tags = new ArrayList<>();
    }

    // ------------------------------------------------------------------ enums

    public enum SourceType {
        POSTGRES, MYSQL;

        public static SourceType from(String value) {
            if (value == null) {
                throw new IllegalArgumentException("missing source type");
            }
            return switch (value.trim().toLowerCase()) {
                case "postgres", "postgresql" -> POSTGRES;
                case "mysql" -> MYSQL;
                default -> throw new IllegalArgumentException("unsupported source type: " + value);
            };
        }

        public boolean isPostgres() {
            return this == POSTGRES;
        }
    }

    public enum JobMode {
        SNAPSHOT_CDC("snapshot+cdc"), SNAPSHOT("snapshot"), CDC("cdc");

        public final String yaml;

        JobMode(String yaml) {
            this.yaml = yaml;
        }

        public static JobMode from(String value) {
            if (value == null) {
                return SNAPSHOT_CDC;
            }
            return switch (value.trim().toLowerCase()) {
                case "snapshot+cdc" -> SNAPSHOT_CDC;
                case "snapshot" -> SNAPSHOT;
                case "cdc" -> CDC;
                default -> throw new IllegalArgumentException("mode must be snapshot+cdc|snapshot|cdc: " + value);
            };
        }

        public boolean includesSnapshot() {
            return this != CDC;
        }

        public boolean includesCdc() {
            return this != SNAPSHOT;
        }
    }

    public enum ConflictStrategy {
        UPSERT("upsert"), APPEND("append"), DELETE_INSERT("delete-insert"), AUTO("auto");

        public final String yaml;

        ConflictStrategy(String yaml) {
            this.yaml = yaml;
        }

        public static ConflictStrategy from(String value) {
            if (value == null) {
                return null;
            }
            return switch (value.trim().toLowerCase()) {
                case "upsert" -> UPSERT;
                case "append" -> APPEND;
                case "delete-insert" -> DELETE_INSERT;
                case "auto" -> AUTO;
                default -> throw new IllegalArgumentException(
                        "conflict strategy must be upsert|append|delete-insert|auto: " + value);
            };
        }
    }

    public enum MissingRowPolicy {
        FETCH_SOURCE, FAIL, INSERT_PARTIAL;

        public static MissingRowPolicy from(String value) {
            if (value == null) {
                return FETCH_SOURCE;
            }
            return switch (value.trim().toLowerCase()) {
                case "fetch-source" -> FETCH_SOURCE;
                case "fail" -> FAIL;
                case "insert-partial" -> INSERT_PARTIAL;
                default -> throw new IllegalArgumentException(
                        "updateMissingRow must be fetch-source|fail|insert-partial: " + value);
            };
        }
    }

    public enum SnapshotMode {
        REPLACE, APPEND, SKIP_IF_EXISTS;

        public static SnapshotMode from(String value) {
            if (value == null) {
                return REPLACE;
            }
            return switch (value.trim().toLowerCase()) {
                case "replace" -> REPLACE;
                case "append" -> APPEND;
                case "skipifexists", "skip-if-exists" -> SKIP_IF_EXISTS;
                default -> throw new IllegalArgumentException(
                        "snapshot.mode must be replace|append|skipIfExists: " + value);
            };
        }
    }


}
