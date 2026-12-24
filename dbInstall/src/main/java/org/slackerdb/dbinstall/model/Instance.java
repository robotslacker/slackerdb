package org.slackerdb.dbinstall.model;

import org.slackerdb.dbinstall.DbType;
import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.MetaType;
import org.slackerdb.installer.Messages;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * 一个数据库实例在一个节点上的定义，保存为 {@code <installDir>/databases/<name>/instance.yaml}。
 *
 * <p>它是该节点上这个实例的唯一事实源：conf 文件由它生成；addNodes 从参考节点读它，在新节点上复建；
 * alterDatabase 改它再重新生成 conf。共享存储与元数据库的连接信息不在这里（取自响应文件的 {@code shared} 段），
 * 所以这里没有任何敏感值。</p>
 */
public final class Instance {

    /** 库名规则：小写字母开头，小写字母、数字、下划线，最长 63 个字符（还要用在服务名和目录名里）。 */
    public static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_]{0,62}");

    /** dbserver / dbproxy 保留的名字。 */
    public static final java.util.Set<String> RESERVED = java.util.Set.of("memory", "sys", "system", "temp",
            "main", "admin", "status", "capabilities", "health");

    /**
     * cluster-lake 库名最长 49 个字符：库名同时是它在共享元数据库里的 schema，dbserver 的系统 lake 用
     * {@code slackerdb_sys_<库名>}，PostgreSQL 标识符最长 63 字节（超出会被静默截断）。
     */
    public static final int MAX_CLUSTER_NAME = 49;

    /** 保留给 dbserver 系统 lake 的 schema 前缀，库名不能以它开头。 */
    public static final String SYSTEM_SCHEMA_PREFIX = "slackerdb_sys";

    /** 代理发现后端用的组播组（端口取数据库服务端口，每个库各用一个）。 */
    public static final String DISCOVERY_GROUP = "239.255.66.66";

    private String name;
    private DbType type;
    private String createdAt;
    private int port;
    private int portX;
    private String dataDir;
    private String memoryLimit;
    private String jvmOpts;
    private final Map<String, String> params = new TreeMap<>();
    private boolean proxyEnabled;
    private int proxyPort;
    private int proxyPortX;
    private String proxyJvmOpts;
    private String discovery;
    /** cluster-lake：在共享元数据库中的 schema（dbserver 的 ducklake_metadata_schema）；null 表示不设置。 */
    private String metadataSchema;
    /**
     * cluster-lake：创建时的元数据库类型；null 表示没有记录（支持类型切换之前创建的，元数据库是 PostgreSQL 或 quack）。
     */
    private MetaType metadataType;
    /** cluster-lake + moraine：节点之间元数据服务的端口；其他为 0。 */
    private int restPort;

    /**
     * 按响应文件中的 {@code database.*} 变量生成。
     *
     * @param v 取变量的字符串值（页面里传 {@code vars()::getString}，动作里传 {@code this::getString}）
     */
    public static Instance fromVars(Function<String, String> v, Parameters catalog) {
        return fromVars(v, catalog, null);
    }

    /** 同上；{@code fixedType} 不为 null 时使用它（alterDatabase：类型取自节点上已有的实例）。 */
    public static Instance fromVars(Function<String, String> v, Parameters catalog, DbType fixedType) {
        Instance i = new Instance();
        i.name = v.apply(Keys.DB_NAME);
        i.type = fixedType != null ? fixedType : DbType.of(v.apply(Keys.DB_TYPE)).orElse(DbType.STANDALONE);
        i.port = intOr(v.apply(Keys.SERVER_PORT), 0);
        i.portX = intOr(v.apply(Keys.SERVER_PORTX), 0);
        i.dataDir = i.type.isSingleNode() ? blankToNull(v.apply(Keys.SERVER_DATADIR)) : null;
        if (i.type == DbType.CLUSTER_LAKE) {
            i.metadataType = SharedSettings.fromVars(v).metaType();
            if (i.metadataType == MetaType.MORAINE) {
                i.restPort = intOr(v.apply(Keys.SERVER_REST_PORT), 0);
            }
        }
        if (i.type == DbType.CLUSTER_LAKE && i.metadataType.isService()) {
            // 多个 cluster-lake 库共用一个元数据库：每个库一个 schema，否则它们会挂到同一个 DuckLake catalog
            String inherited = v.apply(Keys.INTERNAL_METADATA_SCHEMA);
            i.metadataSchema = inherited == null ? i.name
                    : Keys.NO_METADATA_SCHEMA.equals(inherited) ? null : inherited;
        }
        i.memoryLimit = blankToNull(v.apply(Keys.SERVER_MEMORY));
        i.jvmOpts = blankToNull(v.apply(Keys.SERVER_JVM));
        for (ParamDef p : catalog.all()) {
            String val = v.apply(Keys.PARAMS + p.key());
            if (val != null && !val.isBlank() && p.appliesTo(i.type)) {
                i.params.put(p.key(), val.trim());
            }
        }
        String components = v.apply(Keys.COMPONENTS);
        boolean proxyInstalled = components == null
                || java.util.Arrays.asList(components.split("\\s*,\\s*")).contains("dbproxy");
        i.proxyEnabled = proxyInstalled && "true".equalsIgnoreCase(v.apply(Keys.PROXY_ENABLED));
        if (i.proxyEnabled) {
            i.proxyPort = intOr(v.apply(Keys.PROXY_PORT), 0);
            i.proxyPortX = intOr(v.apply(Keys.PROXY_PORTX), 0);
            i.proxyJvmOpts = blankToNull(v.apply(Keys.PROXY_JVM));
            String d = blankToNull(v.apply(Keys.DISCOVERY));
            i.discovery = d != null ? d : DISCOVERY_GROUP + ":" + i.port;
        }
        return i;
    }

    /** 反过来：把定义写回变量（alterDatabase 读入当前值）。 */
    public void toVars(java.util.function.BiConsumer<String, Object> set, Parameters catalog) {
        set.accept(Keys.SERVER_PORT, port);
        set.accept(Keys.SERVER_PORTX, portX);
        if (restPort > 0) {
            set.accept(Keys.SERVER_REST_PORT, restPort);
        }
        set.accept(Keys.SERVER_MEMORY, memoryLimit);
        set.accept(Keys.SERVER_JVM, jvmOpts);
        for (ParamDef p : catalog.all()) {
            set.accept(Keys.PARAMS + p.key(), params.get(p.key()));
        }
        set.accept(Keys.PROXY_ENABLED, proxyEnabled);
        if (proxyEnabled) {
            set.accept(Keys.PROXY_PORT, proxyPort);
            set.accept(Keys.PROXY_PORTX, proxyPortX);
            set.accept(Keys.PROXY_JVM, proxyJvmOpts);
            set.accept(Keys.DISCOVERY, discovery);
        }
    }

    /** 解析 instance.yaml；格式不对时抛 IllegalArgumentException。 */
    public static Instance parse(String yaml) {
        Object root = new Yaml(new SafeConstructor(new LoaderOptions())).load(yaml);
        if (!(root instanceof Map<?, ?> m)) {
            throw new IllegalArgumentException(Messages.get("instance.badFile"));
        }
        Instance i = new Instance();
        i.name = str(m.get("name"));
        i.type = DbType.of(str(m.get("type")))
                .orElseThrow(() -> new IllegalArgumentException(Messages.get("instance.badType", str(m.get("type")))));
        i.createdAt = str(m.get("createdAt"));
        // 修复前创建的 cluster-lake 库没有这一项：保持不设置，否则会挂到一个空的新 catalog 上
        i.metadataSchema = str(m.get("metadataSchema"));
        i.metadataType = MetaType.of(str(m.get("metadataType"))).orElse(null);
        Map<?, ?> server = map(m.get("server"));
        i.restPort = intOr(server.get("restPort"), 0);
        i.port = intOr(server.get("port"), 0);
        i.portX = intOr(server.get("portX"), 0);
        i.dataDir = str(server.get("dataDir"));
        i.memoryLimit = str(server.get("memoryLimit"));
        i.jvmOpts = str(server.get("jvmOpts"));
        map(m.get("params")).forEach((k, val) -> {
            if (val != null) {
                i.params.put(String.valueOf(k), String.valueOf(val));
            }
        });
        Map<?, ?> proxy = map(m.get("proxy"));
        i.proxyEnabled = Boolean.TRUE.equals(proxy.get("enabled"));
        if (i.proxyEnabled) {
            i.proxyPort = intOr(proxy.get("port"), 0);
            i.proxyPortX = intOr(proxy.get("portX"), 0);
            i.proxyJvmOpts = str(proxy.get("jvmOpts"));
            i.discovery = str(proxy.get("discovery"));
        }
        if (i.name == null || !NAME.matcher(i.name).matches()) {
            throw new IllegalArgumentException(Messages.get("instance.badName", i.name));
        }
        return i;
    }

    /** 写成 instance.yaml。 */
    public String render() {
        Map<String, Object> root = definition();
        if (createdAt != null) {
            root.put("createdAt", createdAt);
        }
        DumperOptions o = new DumperOptions();
        o.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        o.setIndent(2);
        return comment(Messages.get("instance.header")) + new Yaml(o).dump(root);
    }

    /** 定义本身（不含创建时间）：两个节点上的同名实例定义相同，才算“配置一致”。 */
    public Map<String, Object> definition() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("name", name);
        root.put("type", type.value());
        if (metadataSchema != null) {
            root.put("metadataSchema", metadataSchema);
        }
        if (metadataType != null) {
            root.put("metadataType", metadataType.value());
        }
        Map<String, Object> server = new LinkedHashMap<>();
        server.put("port", port);
        server.put("portX", portX);
        if (restPort > 0) {
            server.put("restPort", restPort);
        }
        if (dataDir != null) {
            server.put("dataDir", dataDir);
        }
        if (memoryLimit != null) {
            server.put("memoryLimit", memoryLimit);
        }
        if (jvmOpts != null) {
            server.put("jvmOpts", jvmOpts);
        }
        root.put("server", server);
        if (!params.isEmpty()) {
            root.put("params", new LinkedHashMap<>(params));
        }
        Map<String, Object> proxy = new LinkedHashMap<>();
        proxy.put("enabled", proxyEnabled);
        if (proxyEnabled) {
            proxy.put("port", proxyPort);
            proxy.put("portX", proxyPortX);
            if (proxyJvmOpts != null) {
                proxy.put("jvmOpts", proxyJvmOpts);
            }
            proxy.put("discovery", discovery);
        }
        root.put("proxy", proxy);
        return root;
    }

    public boolean sameDefinition(Instance other) {
        if (other == null) {
            return false;
        }
        Map<String, Object> a = definition();
        Map<String, Object> b = other.definition();
        if (other.type == type && other.sameMetadataType(metadataType) && sameMetadataType(other.metadataType)) {
            // 一方没有记录类型（旧版本创建）时不算不同
            a.remove("metadataType");
            b.remove("metadataType");
        }
        return a.equals(b);
    }

    /** 这个库的元数据库是否为 {@code t} 类型；没有记录时 PostgreSQL 和 quack 都算。单机类型的库总是 true。 */
    public boolean sameMetadataType(MetaType t) {
        return type != DbType.CLUSTER_LAKE || metadataType == t
                || metadataType == null && t.isService() || t == null && metadataType.isService();
    }

    /** 本实例在节点上占用的 TCP 端口（server、server 管理口、元数据服务、proxy、proxy 管理口；0 表示随机，不计入）。 */
    public java.util.List<Integer> ports() {
        java.util.List<Integer> out = new java.util.ArrayList<>();
        for (int p : new int[]{port, portX, restPort, proxyEnabled ? proxyPort : 0, proxyEnabled ? proxyPortX : 0}) {
            if (p > 0) {
                out.add(p);
            }
        }
        return out;
    }

    public String serverService() {
        return "slackerdb-" + name + "-server";
    }

    public String proxyService() {
        return "slackerdb-" + name + "-proxy";
    }

    // ------------------------------------------------------------------ 工具

    /** 每行前加 "# "，保证说明文字不会被当成 YAML。 */
    public static String comment(String text) {
        StringBuilder sb = new StringBuilder();
        for (String line : text.split("\n")) {
            sb.append("# ").append(line).append('\n');
        }
        return sb.toString();
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static Map<?, ?> map(Object o) {
        return o instanceof Map<?, ?> m ? m : Map.of();
    }

    private static int intOr(Object o, int dflt) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        if (o == null) {
            return dflt;
        }
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return dflt;
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    // ------------------------------------------------------------------ 读写

    public String name() {
        return name;
    }

    public DbType type() {
        return type;
    }

    public String createdAt() {
        return createdAt;
    }

    public Instance createdAt(String at) {
        this.createdAt = at;
        return this;
    }

    public int port() {
        return port;
    }

    public int portX() {
        return portX;
    }

    public String dataDir() {
        return dataDir;
    }

    public String memoryLimit() {
        return memoryLimit;
    }

    public String jvmOpts() {
        return jvmOpts;
    }

    /** 高级参数（dbserver.conf 的键 → 值），按键排序。 */
    public Map<String, String> params() {
        return params;
    }

    public boolean proxyEnabled() {
        return proxyEnabled;
    }

    public int proxyPort() {
        return proxyPort;
    }

    public int proxyPortX() {
        return proxyPortX;
    }

    public String proxyJvmOpts() {
        return proxyJvmOpts;
    }

    public MetaType metadataType() {
        return metadataType;
    }

    public int restPort() {
        return restPort;
    }

    public String metadataSchema() {
        return metadataSchema;
    }

    public String discovery() {
        return discovery;
    }

    /**
     * 用新的设置修改可变的部分（alterDatabase）：名称、类型、数据目录是只读的，保持不变。
     */
    public Instance withChanges(Instance changed) {
        Instance i = parse(render());
        i.port = changed.port;
        i.portX = changed.portX;
        if (metadataType == MetaType.MORAINE && changed.restPort > 0) {
            i.restPort = changed.restPort;
        }
        i.memoryLimit = changed.memoryLimit;
        i.jvmOpts = changed.jvmOpts;
        i.params.clear();
        i.params.putAll(changed.params);
        i.proxyEnabled = changed.proxyEnabled;
        i.proxyPort = changed.proxyPort;
        i.proxyPortX = changed.proxyPortX;
        i.proxyJvmOpts = changed.proxyJvmOpts;
        i.discovery = changed.discovery;
        return i;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Instance i && Objects.equals(render(), i.render());
    }

    @Override
    public int hashCode() {
        return render().hashCode();
    }

    @Override
    public String toString() {
        return name + "(" + type.value() + ")";
    }
}
