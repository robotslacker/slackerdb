package org.slackerdb.dbinstall.pages;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.MetaType;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.model.NodeLayout;
import org.slackerdb.dbinstall.model.SharedSettings;
import org.slackerdb.dbinstall.model.SiloSettings;
import org.slackerdb.installer.FormPage;
import org.slackerdb.installer.Host;
import org.slackerdb.installer.NodeDirs;
import org.slackerdb.installer.NodesPage;
import org.slackerdb.installer.Result;
import org.slackerdb.installer.Variables;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 集群的共享存储与 DuckLake 元数据库（D5：由客户提供，安装器只写参数）。cluster-lake 数据库使用它们。
 * 元数据库有五种类型（{@link MetaType}），除 moraine 外可以在本页测试连接（{@link MetadataConnectionTest}）。
 * 口令与密钥用密码字段：保存响应文件时不写明文，可以写成 {@code ${env:变量名}}。
 */
public class SharedStoragePage extends FormPage {

    /** 进入本页时，节点上已经部署了 silo：密钥要填它现在的，不能用缺省值。 */
    private volatile boolean siloDeployed;

    @Override
    public void init() {
        setTitle(msg("page.shared.title"));
        setMessage(msg("page.shared.message"));
        addSection(msg("page.shared.storage"));
        addChoice(Keys.STORAGE_TYPE, msg("page.shared.type"))
                .choice(SiloSettings.TYPE, msg("page.shared.type.silo"))
                .choice("s3", msg("page.shared.type.s3"))
                .choice("fs", msg("page.shared.type.fs"))
                .unavailableWhen(SiloSettings.TYPE, this::siloUnavailable)
                .defaultValue("s3");
        addNodeDirsField(Keys.SILO_NODES, msg("page.shared.silo.nodes")).help(msg("page.shared.silo.nodes.help"))
                .visibleWhen(SharedStoragePage::silo);
        addPortField(Keys.SILO_PORT, msg("page.shared.silo.port")).defaultValue(SiloSettings.DEFAULT_PORT)
                .visibleWhen(SharedStoragePage::silo);
        addPortField(Keys.SILO_CONSOLE_PORT, msg("page.shared.silo.consolePort")).defaultValue(SiloSettings.DEFAULT_CONSOLE_PORT)
                .visibleWhen(SharedStoragePage::silo);
        addTextField(Keys.STORAGE_PATH, msg("page.shared.path")).required()
                .defaultValueFrom(() -> silo(vars()) ? "s3://slackerdb/" : null)
                .placeholder("s3://bucket/slackerdb/").help(msg("page.shared.path.help"));
        addTextField(Keys.STORAGE_ENDPOINT, msg("page.shared.endpoint")).optional()
                .placeholder("http://minio.local:9000").help(msg("page.shared.endpoint.help")).visibleWhen(SharedStoragePage::externalS3);
        addTextField(Keys.STORAGE_REGION, msg("page.shared.region")).optional()
                .placeholder("us-east-1").visibleWhen(SharedStoragePage::externalS3);
        addLabel(msg("page.shared.silo.defaultKeys", SiloSettings.DEFAULT_ACCESS_KEY, SiloSettings.DEFAULT_SECRET_KEY))
                .visibleWhen(v -> newSilo());
        addPasswordField(Keys.STORAGE_ACCESS_KEY, msg("page.shared.accessKey")).optional()
                .defaultValueFrom(() -> newSilo() ? SiloSettings.DEFAULT_ACCESS_KEY : null)
                .help(msg("page.shared.secret.help")).visibleWhen(SharedStoragePage::s3);
        addPasswordField(Keys.STORAGE_SECRET_KEY, msg("page.shared.secretKey")).optional()
                .defaultValueFrom(() -> newSilo() ? SiloSettings.DEFAULT_SECRET_KEY : null)
                .visibleWhen(SharedStoragePage::s3);
        addSection(msg("page.shared.metadata"));
        var type = addChoice(Keys.META_TYPE, msg("page.shared.metaType")).help(msg("page.shared.metaType.help"))
                .defaultValueFrom(() -> defaultType().value());
        for (MetaType t : MetaType.values()) {
            type.choice(t.value(), msg("metatype." + t.value()));
        }
        addTextField(Keys.META_URL, msg("page.shared.metaUrl")).required()
                .placeholder("postgres:dbname=ducklake host=pg.local?user=slackerdb").help(msg("page.shared.metaUrl.help"))
                .visibleWhen(v -> type(v).isService());
        addPasswordField(Keys.META_PASSWORD, msg("page.shared.metaPassword")).optional()
                .help(msg("page.shared.secret.help")).visibleWhen(v -> type(v).isService());
        addTextField(Keys.META_PATH, msg("page.shared.metaPath")).optional()
                .help(msg("page.shared.metaPath.help")).visibleWhen(v -> !type(v).isService());
        addPasswordField(Keys.META_REST_TOKEN, msg("page.shared.restToken")).optional()
                .help(msg("page.shared.restToken.help")).visibleWhen(v -> type(v) == MetaType.MORAINE);
        addButton(msg("page.shared.test"), this::testMetadata).visibleWhen(v -> type(v) != MetaType.MORAINE);
    }

    /** 没有选择类型时：有连接串的按连接串（支持类型切换之前的响应文件），否则 moraine；moraine 扩展没有 Windows 的正式构建，Windows 节点缺省 PostgreSQL。 */
    private MetaType defaultType() {
        MetaType byUrl = MetaType.ofUrl(getString(Keys.META_URL));
        return byUrl != null ? byUrl : getNodes().stream().anyMatch(n -> isWindows(n)) ? MetaType.POSTGRES : MetaType.MORAINE;
    }

    static MetaType type(Variables v) {
        return MetaType.of(v.getString(Keys.META_TYPE)).orElse(MetaType.MORAINE);
    }

    private static boolean externalS3(Variables v) {
        return "s3".equals(v.getString(Keys.STORAGE_TYPE));
    }

    /** 由安装程序部署 silo。 */
    private static boolean silo(Variables v) {
        return SiloSettings.TYPE.equals(v.getString(Keys.STORAGE_TYPE));
    }

    private static boolean s3(Variables v) {
        return externalS3(v) || silo(v);
    }

    /** 本次安装会新部署 silo（密钥有缺省值）。 */
    private boolean newSilo() {
        return silo(vars()) && !siloDeployed && OperationPage.op(this::getString) == Operation.INSTALL;
    }

    @Override
    public void onEnter() {
        try {
            siloDeployed = hosts().stream()
                    .anyMatch(h -> h.exists(new NodeLayout(h.installDir(), h.isWindows()).siloLayout()));
        } catch (RuntimeException e) {
            siloDeployed = false;   // 连接不上的节点由本页的校验报告
        }
    }

    @Override
    public String confirmation() {
        return silo(vars()) && OperationPage.op(this::getString) == Operation.INSTALL
                && SiloSettings.DEFAULT_SECRET_KEY.equals(getString(Keys.STORAGE_SECRET_KEY))
                ? msg("page.shared.silo.defaultSecret", SiloSettings.DEFAULT_SECRET_KEY) : null;
    }

    /** 安装包里没有 silo 时不能选择部署它；已经部署的集群做其他操作时不需要安装包里有。 */
    private String siloUnavailable() {
        if (OperationPage.op(this::getString) != Operation.INSTALL
                || hosts().stream().map(Host::platform).distinct().anyMatch(this::packageHasSilo)) {
            return null;
        }
        return msg("page.shared.silo.notInPackage");
    }

    private boolean packageHasSilo(String platform) {
        return packageFiles(platform).stream().anyMatch(f -> f.equals("silo/silo") || f.equals("silo/silo.exe"));
    }

    /** silo 的节点、目录和密钥。 */
    private Result checkSilo() {
        // “local”对其他节点没有意义：换成本机的地址，并写进响应文件，以后的操作沿用
        List<NodeDirs> nodes = getNodeDirs(Keys.SILO_NODES);
        if (nodes.stream().anyMatch(n -> NodesPage.LOCAL.equals(n.addressOrHost()))) {
            set(Keys.SILO_NODES, nodes.stream()
                    .map(n -> NodesPage.LOCAL.equals(n.addressOrHost()) ? n.withAddress(localAddress()) : n).toList());
        }
        SiloSettings silo = SiloSettings.fromVars(this::getString, this::getNodeDirs);
        if (silo.port() == silo.consolePort()) {
            return Result.error(Keys.SILO_CONSOLE_PORT, msg("page.shared.silo.samePort"));
        }
        String user = blank(getString(Keys.STORAGE_ACCESS_KEY));
        if (user.length() < 3) {
            return Result.error(Keys.STORAGE_ACCESS_KEY, msg("page.shared.silo.accessKey"));
        }
        if (blank(getString(Keys.STORAGE_SECRET_KEY)).length() < 8) {
            return Result.error(Keys.STORAGE_SECRET_KEY, msg("page.shared.silo.secretKey"));
        }
        for (String b : SharedSettings.fromVars(this::getString).buckets()) {
            if (!b.matches("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]") || b.contains("..") || b.matches("[\\d.]+")) {
                return Result.error(Keys.STORAGE_PATH, msg("page.shared.silo.bucket", b));
            }
        }
        Operation op = OperationPage.op(this::getString);
        if (op != Operation.INSTALL) {
            for (Host h : hosts()) {
                if (silo.runsOn(h.name()) && !h.exists(new NodeLayout(h.installDir(), h.isWindows()).siloLayout())) {
                    return Result.error(Keys.SILO_NODES, msg("page.shared.silo.notInstalled", h.name()));
                }
            }
            return Result.ok();
        }
        Set<String> addresses = new LinkedHashSet<>();
        for (NodeDirs n : silo.nodes()) {
            if (!addresses.add(n.addressOrHost())) {
                return Result.error(Keys.SILO_NODES, msg("page.shared.silo.sameAddress", n.addressOrHost()));
            }
            for (String d : n.dirs()) {
                if (!d.matches("[^\\s{}?#%]+")) {
                    return Result.error(Keys.SILO_NODES, msg("page.shared.silo.badDir", n.host(), d));
                }
            }
        }
        // 各节点的可执行文件必须完全相同，所以平台要一致
        Set<String> platforms = new LinkedHashSet<>();
        hosts().stream().filter(h -> silo.runsOn(h.name())).forEach(h -> platforms.add(h.platform()));
        if (platforms.size() > 1) {
            return Result.error(Keys.SILO_NODES, msg("page.shared.silo.mixedPlatform", String.join(", ", platforms)));
        }
        for (String p : platforms) {
            if (!packageHasSilo(p)) {
                return Result.error(Keys.SILO_NODES, msg("page.shared.silo.noPlatform", p));
            }
        }
        if (!silo.validDirCount()) {
            return Result.error(Keys.SILO_NODES, msg("page.shared.silo.dirCount", silo.dirCount()));
        }
        List<String> critical = silo.criticalNodes();
        if (getNodes().size() > 1 && !critical.isEmpty()) {
            return Result.warn(Keys.SILO_NODES, msg("page.shared.silo.critical", String.join(", ", critical)));
        }
        return Result.ok();
    }

    @Override
    public boolean isVisible() {
        Operation op = OperationPage.op(this::getString);
        return isCluster() && (op == Operation.INSTALL || op == Operation.ADD_NODES
                || op == Operation.CREATE_DATABASE || op == Operation.ALTER_DATABASE);
    }

    @Override
    public Result validate() {
        Result warning = Result.ok();
        String path = getString(Keys.STORAGE_PATH).trim();
        if (s3(vars())) {
            if (!path.startsWith("s3://") || path.length() <= "s3://".length()) {
                return Result.error(Keys.STORAGE_PATH, msg("page.shared.path.s3"));
            }
            boolean ak = notBlank(getString(Keys.STORAGE_ACCESS_KEY));
            boolean sk = notBlank(getString(Keys.STORAGE_SECRET_KEY));
            if (ak != sk) {
                return Result.error(ak ? Keys.STORAGE_SECRET_KEY : Keys.STORAGE_ACCESS_KEY, msg("page.shared.keyPair"));
            }
            String ep = getString(Keys.STORAGE_ENDPOINT);
            if (externalS3(vars()) && notBlank(ep) && !ep.trim().matches("(https?://)?[A-Za-z0-9.\\-]+(:\\d{1,5})?/?")) {
                return Result.error(Keys.STORAGE_ENDPOINT, msg("page.shared.endpoint.bad"));
            }
            if (silo(vars())) {
                Result silo = checkSilo();
                if (silo.isError()) {
                    return silo;
                }
                warning = silo;
            }
        } else if (!isAbsolute(path)) {
            return Result.error(Keys.STORAGE_PATH, msg("page.shared.path.fs"));
        } else if (hosts().stream().map(org.slackerdb.installer.Host::isWindows).distinct().count() > 1) {
            return Result.error(Keys.STORAGE_TYPE, msg("page.shared.fsMixed"));
        } else if (isWindows() && !path.startsWith("\\\\")) {
            // Windows 服务以 LocalSystem 运行，看不到登录用户映射的盘符：共享文件系统应写 UNC 路径
            warning = Result.warn(Keys.STORAGE_PATH, msg("page.shared.path.windowsUnc", path));
        }
        Result meta = checkMetadata();
        if (!meta.isOk()) {
            return meta;
        }
        Result ext = checkExtensions();
        return ext.isOk() ? warning : ext;
    }

    /** 元数据库各字段的格式，以及类型对节点数的限制。 */
    private Result checkMetadata() {
        MetaType type = type(vars());
        String url = blank(getString(Keys.META_URL));
        String path = blank(getString(Keys.META_PATH));
        switch (type) {
            case POSTGRES, QUACK -> {
                boolean ok = type == MetaType.POSTGRES ? url.matches("postgres:.*\\S.*")
                        : url.matches("quack:[^:?]+:\\d{1,5}(\\?.*)?");
                if (!ok) {
                    return Result.error(Keys.META_URL, msg("page.shared.metaUrl.bad." + type.value()));
                }
                if (url.matches(".*[?&](password|token)=.*") || url.matches(".*\\bpassword\\s*=.*")) {
                    return Result.error(Keys.META_URL, msg("page.shared.metaUrl.noSecret"));
                }
                return Result.ok();
            }
            case SQLITE, DUCKDB -> {
                if (path.isEmpty()) {
                    return Result.error(Keys.META_PATH, msg("page.shared.metaPath.required"));
                }
                if (!isAbsolute(path)) {
                    return Result.error(Keys.META_PATH, msg("page.shared.metaPath.absolute"));
                }
            }
            case MORAINE -> {
                boolean s3 = s3(vars());
                if (!path.isEmpty() && (s3 ? !path.matches("s3://[^/]+/.*") : !isAbsolute(path))) {
                    return Result.error(Keys.META_PATH, msg(s3 ? "page.shared.metaPath.s3" : "page.shared.metaPath.fs"));
                }
                if (s3) {
                    return Result.ok();
                }
            }
        }
        // 元数据是文件（sqlite、duckdb，或共享文件系统上的 moraine）：只能由一个节点使用
        Set<String> nodes = new LinkedHashSet<>(getNodes());
        if (OperationPage.op(this::getString) == Operation.ADD_NODES) {
            nodes.addAll(getList(Keys.ADD_NODES));
        }
        if (nodes.size() > 1) {
            return Result.error(Keys.META_TYPE, msg(type == MetaType.MORAINE ? "page.shared.metaType.moraineFs"
                    : "page.shared.metaType.oneNode", msg("metatype." + type.value()), nodes.size()));
        }
        return Result.ok();
    }

    /** 要装到节点上的安装包里有这个类型需要的扩展（例如 Windows 的安装包可以不带 moraine）。 */
    private Result checkExtensions() {
        if (!OperationPage.op(this::getString).installsProgram()) {
            return Result.ok();
        }
        MetaType type = type(vars());
        for (String platform : hosts().stream().map(org.slackerdb.installer.Host::platform).distinct().toList()) {
            Set<String> files = packageFiles(platform);
            for (String ext : type.extensions()) {
                if (files.stream().noneMatch(f -> f.startsWith("extensions/") && f.endsWith("/" + ext + ".duckdb_extension"))) {
                    return Result.error(Keys.META_TYPE, msg("page.shared.metaType.noExtension",
                            msg("metatype." + type.value()), platform, ext));
                }
            }
        }
        return Result.ok();
    }

    /** “测试连接”按钮。 */
    Result testMetadata() {
        Result r = checkMetadata();
        if (!r.isOk()) {
            return r;
        }
        SharedSettings s = SharedSettings.fromVars(this::getString);
        List<String> problems = onHosts(s);
        if (!problems.isEmpty()) {
            return Result.error(String.join("\n", problems));
        }
        if (s.metaType().isFile()) {
            return Result.info(msg("page.shared.test.fileOk", s.probeLocation()));
        }
        String platform = localPlatform();
        String unavailable = MetadataConnectionTest.unavailable(packageFiles(platform), s.metaType());
        if (unavailable != null) {
            return Result.warn(msg("page.shared.test.noLogin", unavailable));
        }
        String failure = MetadataConnectionTest.login(s, (filter, dir) -> extractPackageFiles(platform, filter, dir));
        return failure == null ? Result.info(msg("page.shared.test.ok"))
                : Result.error(msg("page.shared.test.loginFailed", failure));
    }

    /** 每个节点：元数据服务的端口能连上，或元数据目录可写。返回有问题的节点。 */
    private List<String> onHosts(SharedSettings s) {
        return hosts().stream().map(h -> {
            if (s.metaType().isFile()) {
                return h.isWritable(s.probeLocation()) ? null : msg("page.shared.test.notWritable", h.name(), s.probeLocation());
            }
            String[] hp = MetadataConnectionTest.hostPort(s.probeLocation());
            String error = hp == null ? null : h.connectError(hp[0], Integer.parseInt(hp[1]));
            return error == null ? null : msg("page.shared.test.unreachable", h.name(), hp[0] + ":" + hp[1], error);
        }).filter(java.util.Objects::nonNull).toList();
    }

    private static boolean isAbsolute(String path) {
        return path.startsWith("/") || path.matches("[A-Za-z]:\\\\.*") || path.matches("\\\\\\\\[^\\\\]+\\\\.+");
    }

    private static String blank(String s) {
        return s == null ? "" : s.trim();
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
