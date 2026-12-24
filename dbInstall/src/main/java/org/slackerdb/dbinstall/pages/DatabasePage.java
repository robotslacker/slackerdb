package org.slackerdb.dbinstall.pages;

import org.slackerdb.dbinstall.DbType;
import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.MetaType;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.Targets;
import org.slackerdb.dbinstall.model.Instance;
import org.slackerdb.dbinstall.model.Inventory;
import org.slackerdb.dbinstall.model.Parameters;
import org.slackerdb.installer.FormPage;
import org.slackerdb.installer.Result;
import org.slackerdb.installer.Variables;

import java.util.List;
import java.util.Map;

/** createDatabase / dropDatabase / alterDatabase 的目标库（设计 5.4–5.6）；install 时可以选择一并创建一个库。 */
public class DatabasePage extends FormPage {

    @Override
    public void init() {
        setTitle(msg("page.database.title"));
        setMessage(msg("page.database.message"));
        // 终端模式缺省不创建：以前的 install 响应文件行为不变
        addCheckbox(Keys.DB_CREATE, msg("page.database.create")).defaultValue(!isHeadless())
                .help(msg("page.database.create.help")).visibleWhen(v -> op(v) == Operation.INSTALL);
        addTextField(Keys.DB_NAME, msg("page.database.name")).required().help(msg("page.database.name.help"))
                .visibleWhen(v -> op(v) != Operation.INSTALL || creates(v));
        addChoice(Keys.DB_TYPE, msg("page.database.type"))
                .choice(DbType.STANDALONE.value(), msg("dbtype.standalone"))
                .choice(DbType.STANDALONE_LAKE.value(), msg("dbtype.standalone-lake"))
                .choice(DbType.CLUSTER_LAKE.value(), msg("dbtype.cluster-lake"))
                // 集群模式下新建库默认用 cluster-lake
                .defaultValueFrom(() -> (isCluster() ? DbType.CLUSTER_LAKE : DbType.STANDALONE).value())
                .help(msg("page.database.type.help"))
                .visibleWhen(DatabasePage::creates);
        addListField(Keys.DB_NODES, msg("page.database.nodes")).optional().help(msg("page.database.nodes.help"))
                .visibleWhen(v -> creates(v) && severalNodes(v));
        addListField(Keys.DROP_NODES, msg("page.database.dropNodes")).optional().help(msg("page.database.dropNodes.help"))
                .visibleWhen(v -> op(v) == Operation.DROP_DATABASE && severalNodes(v));
    }

    static boolean creates(Variables v) {
        return Operation.createsDatabase(v::getString);
    }

    static Operation op(Variables v) {
        return Operation.of(v.getString(Keys.OPERATION));
    }

    private static boolean severalNodes(Variables v) {
        return cluster(v) || v.getList(Keys.NODES).size() > 1;
    }

    static boolean cluster(Variables v) {
        return "cluster".equals(v.getString(Keys.MODE));
    }

    @Override
    public boolean isVisible() {
        Operation op = OperationPage.op(this::getString);
        return op.isDatabase() || op == Operation.INSTALL;
    }

    @Override
    public Result validate() {
        Operation op = OperationPage.op(this::getString);
        if (op == Operation.INSTALL) {
            if (!creates(vars())) {
                return isHeadless() && vars().isSet(Keys.DB_NAME) && !vars().isSet(Keys.DB_CREATE)
                        ? Result.warn(Keys.DB_CREATE, msg("page.database.create.ignored")) : Result.ok();
            }
            op = Operation.CREATE_DATABASE;   // 以下规则与 createDatabase 相同
        }
        String name = getString(Keys.DB_NAME).trim();
        if (!Instance.NAME.matcher(name).matches()) {
            return Result.error(Keys.DB_NAME, msg("page.database.name.bad"));
        }
        if (Instance.RESERVED.contains(name)) {
            return Result.error(Keys.DB_NAME, msg("page.database.name.reserved", name));
        }
        List<String> nodes = getNodes();
        List<String> targets = Targets.of(op, this::getList);
        if (targets != null) {
            String key = op == Operation.DROP_DATABASE ? Keys.DROP_NODES : Keys.DB_NODES;
            for (String n : targets) {
                if (!nodes.contains(n)) {
                    return Result.error(key, msg("page.database.unknownNode", n));
                }
            }
        }
        Map<String, Inventory> inv;
        try {
            inv = Nodes.inventories(hosts());
        } catch (RuntimeException e) {
            return Result.error(Keys.DIR, e.getMessage());
        }
        Instance existing = Nodes.find(inv, name);
        if (existing != null && isCluster() && op != Operation.DROP_DATABASE) {
            MetaType want = SharedStoragePage.type(vars());
            if (!existing.sameMetadataType(want)) {
                return Result.error(Keys.DB_NAME, msg("page.database.metadataType", name,
                        existing.metadataType() == null ? "postgres / quack" : existing.metadataType().value(), want.value()));
            }
        }
        switch (op) {
            case CREATE_DATABASE -> {
                DbType type = DbType.of(getString(Keys.DB_TYPE)).orElse(DbType.STANDALONE);
                if (type == DbType.CLUSTER_LAKE && !isCluster()) {
                    return Result.error(Keys.DB_TYPE, msg("page.database.type.needCluster"));
                }
                if ((isCluster() || nodes.size() > 1) && type.isSingleNode() && (targets == null || targets.size() != 1)) {
                    return Result.error(Keys.DB_NODES, msg("page.database.type.oneNode", msg("dbtype." + type.value())));
                }
                if (existing != null && existing.type() != type) {
                    return Result.error(Keys.DB_NAME, msg("page.database.exists", name, existing.type().value()));
                }
                if (name.startsWith(Instance.SYSTEM_SCHEMA_PREFIX)) {
                    return Result.error(Keys.DB_NAME, msg("page.database.name.reserved", name));
                }
                if (type == DbType.CLUSTER_LAKE && name.length() > Instance.MAX_CLUSTER_NAME) {
                    return Result.error(Keys.DB_NAME, msg("page.database.name.tooLong", Instance.MAX_CLUSTER_NAME));
                }
                // 在其他节点上已有这个库时沿用它的元数据 schema（修复前创建的库没有 schema），保证各节点挂到同一个 catalog
                set(Keys.INTERNAL_METADATA_SCHEMA, existing != null && existing.type() == DbType.CLUSTER_LAKE
                        ? (existing.metadataSchema() == null ? Keys.NO_METADATA_SCHEMA : existing.metadataSchema()) : null);
            }
            case DROP_DATABASE, ALTER_DATABASE -> {
                boolean found = inv.entrySet().stream()
                        .anyMatch(e -> (targets == null || targets.contains(e.getKey())) && e.getValue().has(name));
                if (!found) {
                    return Result.error(Keys.DB_NAME, msg("page.database.missing", name));
                }
                if (op == Operation.ALTER_DATABASE) {
                    loadForAlter(existing);
                }
            }
            default -> {
            }
        }
        return Result.ok();
    }

    /**
     * alterDatabase：用节点上的当前定义补齐没有填写的设置，这样响应文件里只写要改的键就可以。
     * 同一个库只读一次（回到本页再前进不会覆盖用户在后面页面上的修改）。
     */
    private void loadForAlter(Instance have) {
        if (have.name().equals(getString(Keys.INTERNAL_ALTER_LOADED))) {
            return;
        }
        have.toVars((k, v) -> {
            if (!vars().isSet(k) && v != null) {
                set(k, v);
            }
        }, Parameters.defaults());
        set(Keys.INTERNAL_ALTER_BEFORE, have.render());
        set(Keys.INTERNAL_ALTER_LOADED, have.name());
    }

    @Override
    public String confirmation() {
        return OperationPage.op(this::getString) == Operation.DROP_DATABASE
                ? msg("page.database.dropConfirm", getString(Keys.DB_NAME)) : null;
    }
}
