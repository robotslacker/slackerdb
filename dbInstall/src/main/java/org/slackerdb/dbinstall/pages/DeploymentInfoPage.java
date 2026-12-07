package org.slackerdb.dbinstall.pages;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.model.Instance;
import org.slackerdb.dbinstall.model.Inventory;
import org.slackerdb.installer.InstallerPage;

import java.util.Map;
import java.util.stream.Collectors;

/** 管理类操作：显示各节点现有的数据库实例（从节点上的 databases/ 读取，没有单独的清单文件，D6）。 */
public class DeploymentInfoPage extends InstallerPage {

    @Override
    public void init() {
        setTitle(msg("page.info.title"));
    }

    @Override
    public boolean isVisible() {
        return OperationPage.op(this::getString).isManagement();
    }

    @Override
    public void onEnter() {
        StringBuilder sb = new StringBuilder(msg("page.info.message"));
        Map<String, Inventory> inv;
        try {
            inv = Nodes.inventories(hosts(), getString(Keys.DIR));
        } catch (RuntimeException e) {
            setMessage(sb + "\n" + e.getMessage());
            return;
        }
        inv.forEach((node, i) -> {
            String dbs = i.instances().values().stream().map(DeploymentInfoPage::describe)
                    .collect(Collectors.joining(", "));
            sb.append('\n').append(msg("page.info.node", node, dbs.isEmpty() ? msg("page.info.none") : dbs));
            i.problems().forEach(p -> sb.append('\n').append(msg("page.info.problem", p)));
        });
        setMessage(sb.toString());
    }

    static String describe(Instance i) {
        return i.name() + " (" + i.type().value() + ", " + i.port() + (i.proxyEnabled() ? "/" + i.proxyPort() : "") + ")";
    }
}
