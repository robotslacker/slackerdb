package org.slackerdb.dbinstall;

import org.slackerdb.installer.ComponentsPage;
import org.slackerdb.installer.DeploymentModePage;
import org.slackerdb.installer.NodesPage;
import org.slackerdb.installer.SelectSoftwareTargetPage;

/**
 * 安装变量（= 响应文件路径）的 key。框架页面的 key 也在这里列出，便于查找。
 *
 * <pre>
 * operation: createDatabase
 * install:   { mode, dir, components, nodes, ssh: {...} }      # 部署段（框架页面）
 * shared:    { storage: {...}, metadata: {...} }               # 集群：共享存储与 DuckLake 元数据库
 * console:   { port, jvmOpts }                                 # dbdesk
 * cluster:   { addNodes, referenceNode, removeNodes }          # 扩缩容
 * database:  { name, type, nodes, dropNodes, server: {...}, proxy: {...}, params: {...} }
 * </pre>
 */
public final class Keys {

    private Keys() {
    }

    public static final String OPERATION = "operation";

    // 部署段（框架默认页面）
    public static final String MODE = DeploymentModePage.MODE;
    public static final String NODES = NodesPage.NODES;
    public static final String DIR = SelectSoftwareTargetPage.DIR;
    public static final String COMPONENTS = ComponentsPage.COMPONENTS;

    // 共享存储与元数据库（集群）
    public static final String STORAGE_TYPE = "shared.storage.type";
    public static final String STORAGE_PATH = "shared.storage.path";
    /** 部署 silo 的节点和每个节点上的目录（{@code shared.storage.type: silo}）。 */
    public static final String SILO_NODES = "shared.storage.silo.nodes";
    public static final String SILO_PORT = "shared.storage.silo.port";
    public static final String SILO_CONSOLE_PORT = "shared.storage.silo.consolePort";
    public static final String STORAGE_ENDPOINT = "shared.storage.endpoint";
    public static final String STORAGE_REGION = "shared.storage.region";
    public static final String STORAGE_ACCESS_KEY = "shared.storage.accessKey";
    public static final String STORAGE_SECRET_KEY = "shared.storage.secretKey";
    /** {@link MetaType} 的值；响应文件没写时按连接串判断。 */
    public static final String META_TYPE = "shared.metadata.type";
    public static final String META_URL = "shared.metadata.url";
    public static final String META_PASSWORD = "shared.metadata.password";

    /** sqlite / duckdb：元数据文件所在目录；moraine：catalog 的根路径（可以不填）。 */
    public static final String META_PATH = "shared.metadata.path";
    /** moraine：节点之间 REST 访问用的 token（可以不填）。 */
    public static final String META_REST_TOKEN = "shared.metadata.restToken";

    // 控制台（dbdesk）
    public static final String CONSOLE_PORT = "console.port";
    public static final String CONSOLE_JVM = "console.jvmOpts";

    // 扩缩容
    public static final String ADD_NODES = "cluster.addNodes";
    public static final String REFERENCE_NODE = "cluster.referenceNode";
    public static final String REMOVE_NODES = "cluster.removeNodes";

    // 数据库
    /** install：安装程序时一并创建数据库。 */
    public static final String DB_CREATE = "database.create";
    public static final String DB_NAME = "database.name";
    public static final String DB_TYPE = "database.type";
    public static final String DB_NODES = "database.nodes";
    public static final String DROP_NODES = "database.dropNodes";
    public static final String SERVER_PORT = "database.server.port";
    public static final String SERVER_PORTX = "database.server.portX";
    /** cluster-lake + moraine：主节点向其他节点提供元数据服务的端口。 */
    public static final String SERVER_REST_PORT = "database.server.restPort";
    public static final String SERVER_DATADIR = "database.server.dataDir";
    public static final String SERVER_MEMORY = "database.server.memoryLimit";
    public static final String SERVER_JVM = "database.server.jvmOpts";
    public static final String PROXY_ENABLED = "database.proxy.enabled";
    public static final String PROXY_PORT = "database.proxy.port";
    public static final String PROXY_PORTX = "database.proxy.portX";
    public static final String PROXY_JVM = "database.proxy.jvmOpts";
    public static final String DISCOVERY = "database.proxy.discovery";
    /** 高级参数：{@code database.params.<dbserver.conf 的键>}，由 parameters.yaml 声明。 */
    public static final String PARAMS = "database.params.";

    // 页面之间传递、不写入响应文件的内部状态（没有声明为字段，所以不会被保存）
    /** addNodes：从参考节点读出的集群数据库定义（instance.yaml 文本，按库名分隔）。 */
    public static final String INTERNAL_REFERENCE = "_internal.referenceInstances";
    /** addNodes：已经合并进 install.nodes 的新节点（主机名）。 */
    public static final String INTERNAL_MERGED_NODES = "_internal.mergedNodes";
    /** alterDatabase：已经从节点读入当前值的库名。 */
    public static final String INTERNAL_ALTER_LOADED = "_internal.alterLoaded";
    /** alterDatabase：修改前的定义（instance.yaml 文本），用来判断哪些项变了。 */
    public static final String INTERNAL_ALTER_BEFORE = "_internal.alterBefore";
    /**
     * createDatabase：这个库在其他节点上已有时，沿用那里的元数据 schema（{@link #NO_METADATA_SCHEMA}：
     * 没有 schema，即修复前创建的库）。未设置时新建的 cluster-lake 库用库名作 schema。
     */
    public static final String INTERNAL_METADATA_SCHEMA = "_internal.metadataSchema";
    /** {@link #INTERNAL_METADATA_SCHEMA} 的“没有 schema”（变量不能存空串：空串等于未设置）。 */
    public static final String NO_METADATA_SCHEMA = "-";
}
