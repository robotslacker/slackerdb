package org.slackerdb.installer.internal.engine;

import org.slackerdb.installer.internal.i18n.I18n;

/** 节点状态。 */
public enum NodeStatus {
    PENDING,
    CONNECT_FAILED,
    CHECKED,
    CHECK_FAILED,
    RUNNING,
    SUCCEEDED,
    FAILED,
    ABORTED,
    POSTCHECK_FAILED,
    SKIPPED;

    public String label() {
        return I18n.t("enum.nodeStatus." + name());
    }

    public boolean isFinal() {
        return this != PENDING && this != RUNNING && this != CHECKED;
    }
}
