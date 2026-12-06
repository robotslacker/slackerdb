package org.slackerdb.installer.internal.service;

import org.slackerdb.installer.internal.i18n.I18n;

/** 服务状态。 */
public enum ServiceStatus {
    RUNNING,
    STOPPED,
    FAILED,
    NOT_INSTALLED,
    UNKNOWN;

    public String label() {
        return I18n.t("enum.serviceStatus." + name());
    }
}
