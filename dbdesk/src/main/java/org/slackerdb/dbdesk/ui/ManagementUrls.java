package org.slackerdb.dbdesk.ui;

import org.slackerdb.dbdesk.access.ConnectionProfile;
import org.slackerdb.dbdesk.access.ConnectionStore;

import java.util.List;

/** 视图取管理口地址的统一入口：优先第一条连接配置，否则用本机默认。 */
final class ManagementUrls {

    private static final String FALLBACK = "http://127.0.0.1:8409";

    private ManagementUrls() {
    }

    static String current() {
        List<ConnectionProfile> profiles = ConnectionStore.defaultStore().load();
        if (profiles.isEmpty()) {
            return FALLBACK;
        }
        String url = profiles.get(0).managementUrl();
        return url == null || url.isBlank() ? FALLBACK : url;
    }
}
