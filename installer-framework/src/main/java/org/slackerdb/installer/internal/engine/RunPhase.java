package org.slackerdb.installer.internal.engine;

import org.slackerdb.installer.internal.i18n.I18n;

/** 执行阶段（顺序固定，F-ENG-03）。 */
public enum RunPhase {
    VALIDATE,
    PLAN,
    CONNECT,
    PRECHECK,
    EXECUTE,
    POSTCHECK,
    FINISH;

    public String label() {
        return I18n.t("enum.phase." + name());
    }
}
