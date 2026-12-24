package org.slackerdb.dbinstall.actions;

import org.slackerdb.dbinstall.model.NodeLayout;
import org.slackerdb.installer.ActionContext;
import org.slackerdb.installer.Messages;

import java.util.Comparator;

/** 在节点的 jlib/ 下按名字模式找 jar（jar 名带版本号，不能写死）。 */
final class Jars {

    private Jars() {
    }

    static String find(ActionContext ctx, NodeLayout l, String prefix, String suffix) {
        return ctx.list(l.jlib()).stream()
                .filter(n -> n.startsWith(prefix) && n.endsWith(suffix) && !n.endsWith("-sources.jar"))
                .max(Comparator.naturalOrder())
                .map(n -> l.path("jlib/" + n))
                .orElseThrow(() -> new IllegalStateException(Messages.get("action.jarMissing", prefix + "*" + suffix, l.jlib())));
    }

    static String server(ActionContext ctx, NodeLayout l) {
        return find(ctx, l, "slackerdb-dbserver-", "-standalone.jar");
    }

    /** 本节点的离线扩展目录里有没有 {@code name}（{@code extensions/v<版本>/<平台>/<name>.duckdb_extension}）。 */
    static boolean hasExtension(ActionContext ctx, NodeLayout l, String name) {
        for (String version : ctx.list(l.extensionsDir())) {
            for (String platform : ctx.list(l.path("extensions/" + version))) {
                if (ctx.exists(l.path("extensions/" + version + "/" + platform + "/" + name + ".duckdb_extension"))) {
                    return true;
                }
            }
        }
        return false;
    }

    static String proxy(ActionContext ctx, NodeLayout l) {
        return find(ctx, l, "slackerdb-dbproxy-", "-standalone.jar");
    }

    static String desk(ActionContext ctx, NodeLayout l) {
        return find(ctx, l, "slackerdb-dbdesk-", "-standalone.jar");
    }
}
