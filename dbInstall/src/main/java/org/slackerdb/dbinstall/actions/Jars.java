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

    static String proxy(ActionContext ctx, NodeLayout l) {
        return find(ctx, l, "slackerdb-dbproxy-", "-standalone.jar");
    }

    static String desk(ActionContext ctx, NodeLayout l) {
        return find(ctx, l, "slackerdb-dbdesk-", "-standalone.jar");
    }
}
