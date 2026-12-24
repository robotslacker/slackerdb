package org.slackerdb.dbinstall.pages;

import org.slackerdb.dbinstall.DbType;
import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.MetaType;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.model.Instance;
import org.slackerdb.dbinstall.model.ParamDef;
import org.slackerdb.dbinstall.model.Parameters;
import org.slackerdb.installer.Field;
import org.slackerdb.installer.FormPage;
import org.slackerdb.installer.Messages;
import org.slackerdb.installer.Result;
import org.slackerdb.installer.Variables;

import java.util.Objects;

/**
 * dbserver 实例设置（createDatabase / alterDatabase，以及 install 时一并创建的库）。高级参数由 {@code parameters.yaml} 驱动：
 * 新增一个参数只需改那个文件和消息文件里的说明。
 */
public class DbServerPage extends FormPage {

    static final java.util.regex.Pattern MEMORY = java.util.regex.Pattern.compile(
            "(?i)\\d+(\\.\\d+)?\\s*(K|M|G|T)?(i?B)?|\\d{1,2}%|100%");

    @Override
    public void init() {
        setTitle(msg("page.server.title"));
        setMessage(msg("page.server.message"));
        addPortField(Keys.SERVER_PORT, msg("page.server.port")).defaultValue(4309);
        addPortField(Keys.SERVER_PORTX, msg("page.server.portX")).defaultValue(4310).help(msg("page.server.portX.help"));
        addPortField(Keys.SERVER_REST_PORT, msg("page.server.restPort")).defaultValue(4311)
                .help(msg("page.server.restPort.help")).visibleWhen(DbServerPage::usesRestPort);
        addDirectoryField(Keys.SERVER_DATADIR, msg("page.server.dataDir"))
                .defaultValueFrom(() -> onWindows() ? "C:\\slackerdb-data" : "/var/lib/slackerdb")
                .dataDirectory().help(msg("page.server.dataDir.help"))
                .visibleWhen(v -> DatabasePage.creates(v) && type(v).isSingleNode())
                .onlyOnNodes(() -> getList(Keys.DB_NODES));
        addTextField(Keys.SERVER_MEMORY, msg("page.server.memory")).optional().placeholder("60%")
                .help(msg("page.server.memory.help"));
        addTextField(Keys.SERVER_JVM, msg("page.server.jvm")).defaultValue("-Xms4g -Xmx4g").optional()
                .help(msg("page.jvm.help"));
        addSection(msg("page.server.advanced"));
        for (ParamDef p : Parameters.defaults().all()) {
            String key = Keys.PARAMS + p.key();
            Field f = switch (p.type()) {
                case "int" -> {
                    Field i = addIntegerField(key, p.key());
                    if (p.min() != null && p.max() != null) {
                        i.range(p.min(), p.max());
                    }
                    yield i;
                }
                case "choice", "bool" -> {
                    Field c = addChoice(key, p.key());
                    for (String v : "bool".equals(p.type()) ? java.util.List.of("true", "false") : p.choices()) {
                        c.choice(v);
                    }
                    yield c;
                }
                default -> addTextField(key, p.key());
            };
            f.optional().help(msg("param." + p.key() + ".help")
                    + (p.isReadOnly() ? msg("page.server.param.readonly") : ""));
            if (!p.appliesTo(DbType.STANDALONE) || !p.appliesTo(DbType.CLUSTER_LAKE)) {
                f.visibleWhen(v -> p.appliesTo(type(v)));
            }
        }
    }

    /** 单节点类型的库所在的那个节点是 Windows（混合平台的集群里各节点不同）。 */
    private boolean onWindows() {
        java.util.List<String> nodes = getList(Keys.DB_NODES);
        nodes = nodes.isEmpty() ? getNodes() : nodes;
        return !nodes.isEmpty() && isWindows(nodes.getFirst());
    }

    static DbType type(Variables v) {
        return DbType.of(v.getString(Keys.DB_TYPE)).orElse(DbType.STANDALONE);
    }

    /** 库使用 moraine 元数据库（修改时看节点上的现有定义）。 */
    static boolean usesRestPort(Variables v) {
        if (DatabasePage.op(v) == Operation.ALTER_DATABASE) {
            String before = v.getString(Keys.INTERNAL_ALTER_BEFORE);
            return before != null && Instance.parse(before).metadataType() == MetaType.MORAINE;
        }
        return DatabasePage.cluster(v) && type(v) == DbType.CLUSTER_LAKE && SharedStoragePage.type(v) == MetaType.MORAINE;
    }

    @Override
    public boolean isVisible() {
        return DatabasePage.creates(vars()) || DatabasePage.op(vars()) == Operation.ALTER_DATABASE;
    }

    @Override
    public Result validate() {
        Integer port = getInt(Keys.SERVER_PORT);
        Integer portX = getInt(Keys.SERVER_PORTX);
        if (Objects.equals(port, portX)) {
            return Result.error(Keys.SERVER_PORTX, msg("page.server.samePort"));
        }
        if (usesRestPort(vars())) {
            Integer rest = getInt(Keys.SERVER_REST_PORT);
            if (Objects.equals(rest, port) || Objects.equals(rest, portX)) {
                return Result.error(Keys.SERVER_REST_PORT, msg("page.server.restPort.clash"));
            }
            if ("READ_ONLY".equalsIgnoreCase(getString(Keys.PARAMS + "access_mode"))) {
                return Result.error(Keys.PARAMS + "access_mode", msg("page.server.moraineReadOnly"));
            }
        }
        String mem = getString(Keys.SERVER_MEMORY);
        if (mem != null && !mem.isBlank() && !MEMORY.matcher(mem.trim()).matches()) {
            return Result.error(Keys.SERVER_MEMORY, msg("page.server.memory.bad"));
        }
        Result jvm = checkJvm(this, Keys.SERVER_JVM, getString(Keys.SERVER_JVM));
        if (!jvm.isOk()) {
            return jvm;
        }
        if (OperationPage.op(this::getString) == Operation.ALTER_DATABASE) {
            String before = getString(Keys.INTERNAL_ALTER_BEFORE);
            if (before != null) {
                Instance have = Instance.parse(before);
                for (ParamDef p : Parameters.defaults().all()) {
                    String now = getString(Keys.PARAMS + p.key());
                    String was = have.params().get(p.key());
                    if (p.isReadOnly() && !Objects.equals(blank(now), blank(was))) {
                        return Result.error(Keys.PARAMS + p.key(), msg("page.server.param.cannotChange", p.key()));
                    }
                }
            }
        }
        return Result.ok();
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    /** JVM 参数：只允许以 - 开头的选项（它们放进服务的环境变量，按空格拆分）。 */
    static Result checkJvm(Object page, String key, String value) {
        if (value == null || value.isBlank()) {
            return Result.ok();
        }
        for (String t : value.trim().split("\\s+")) {
            if (!t.startsWith("-") || t.contains("\"") || t.contains("'")) {
                return Result.error(key, Messages.get("page.jvm.bad", t));
            }
        }
        return Result.ok();
    }
}
