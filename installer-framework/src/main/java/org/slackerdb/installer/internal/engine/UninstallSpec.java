package org.slackerdb.installer.internal.engine;

import org.slackerdb.installer.internal.response.ActionSpec;

/**
 * 卸载动作的参数：要卸载的安装目录在 {@code deployment.installDir}，另加数据保留策略。
 */
public class UninstallSpec extends ActionSpec {

    private boolean removeData;

    /** 为 true 时同时删除登记为数据的目录；默认保留。 */
    public boolean isRemoveData() {
        return removeData;
    }

    public void setRemoveData(boolean removeData) {
        this.removeData = removeData;
    }
}
