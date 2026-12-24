package org.slackerdb.dbinstall.pages;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.model.Instance;
import org.slackerdb.installer.FormPage;
import org.slackerdb.installer.Result;

import java.util.List;
import java.util.Objects;

/**
 * 实例的代理 dbproxy（可选）。代理与 dbserver 通过组播自动发现：同一个库在各节点上的 dbserver
 * 都向同一个组播地址通告，任何一个节点上的代理都能把连接分发到所有节点（设计 6.2）。
 */
public class ProxyPage extends FormPage {

    @Override
    public void init() {
        setTitle(msg("page.proxy.title"));
        setMessage(msg("page.proxy.message"));
        addCheckbox(Keys.PROXY_ENABLED, msg("page.proxy.enabled")).defaultValue(true);
        addPortField(Keys.PROXY_PORT, msg("page.proxy.port")).defaultValue(4320)
                .visibleWhen(v -> v.getBool(Keys.PROXY_ENABLED));
        addPortField(Keys.PROXY_PORTX, msg("page.proxy.portX")).defaultValue(4321)
                .visibleWhen(v -> v.getBool(Keys.PROXY_ENABLED));
        addTextField(Keys.PROXY_JVM, msg("page.proxy.jvm")).defaultValue("-Xms1g -Xmx1g").optional()
                .help(msg("page.jvm.help")).visibleWhen(v -> v.getBool(Keys.PROXY_ENABLED));
        addTextField(Keys.DISCOVERY, msg("page.proxy.discovery")).optional()
                .placeholder(Instance.DISCOVERY_GROUP + ":4309").help(msg("page.proxy.discovery.help"))
                .visibleWhen(v -> v.getBool(Keys.PROXY_ENABLED));
    }

    @Override
    public boolean isVisible() {
        Operation op = OperationPage.op(this::getString);
        return (op == Operation.CREATE_DATABASE || op == Operation.ALTER_DATABASE)
                && getList(Keys.COMPONENTS).contains("dbproxy");
    }

    @Override
    public Result validate() {
        if (!getBool(Keys.PROXY_ENABLED)) {
            return Result.ok();
        }
        Integer p = getInt(Keys.PROXY_PORT);
        Integer px = getInt(Keys.PROXY_PORTX);
        List<Integer> server = java.util.Arrays.asList(getInt(Keys.SERVER_PORT), getInt(Keys.SERVER_PORTX),
                DbServerPage.usesRestPort(vars()) ? getInt(Keys.SERVER_REST_PORT) : null);
        if (Objects.equals(p, px) || server.contains(p)) {
            return Result.error(Keys.PROXY_PORT, msg("page.proxy.portClash"));
        }
        if (server.contains(px)) {
            return Result.error(Keys.PROXY_PORTX, msg("page.proxy.portClash"));
        }
        String d = getString(Keys.DISCOVERY);
        if (d != null && !d.isBlank()) {
            String[] hp = d.trim().split(":");
            if (hp.length != 2 || !hp[1].matches("\\d{1,5}") || !isMulticast(hp[0])) {
                return Result.error(Keys.DISCOVERY, msg("page.proxy.discovery.bad"));
            }
        }
        return DbServerPage.checkJvm(this, Keys.PROXY_JVM, getString(Keys.PROXY_JVM));
    }

    static boolean isMulticast(String ip) {
        String[] p = ip.split("\\.");
        if (p.length != 4) {
            return false;
        }
        try {
            int first = Integer.parseInt(p[0]);
            for (String s : p) {
                int n = Integer.parseInt(s);
                if (n < 0 || n > 255) {
                    return false;
                }
            }
            return first >= 224 && first <= 239;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
