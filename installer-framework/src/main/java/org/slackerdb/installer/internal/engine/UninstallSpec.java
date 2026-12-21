package org.slackerdb.installer.internal.engine;

import org.slackerdb.installer.internal.response.ActionSpec;

/**
 * 卸载动作的参数：要卸载的安装目录在 {@code deployment.installDir}（集群时还有节点与 SSH 登录），另加数据保留策略。
 */
public class UninstallSpec extends ActionSpec {

    private boolean removeData;

    /** SSH 口令、密钥口令：日志里替换掉。 */
    @Override
    public java.util.Set<String> secretValues(java.util.function.Function<String, String> env) {
        var ssh = getDeployment().getSsh();
        if (ssh == null) {
            return java.util.Set.of();
        }
        java.util.Set<String> out = new java.util.HashSet<>();
        for (String s : new String[] {ssh.getPassword(), ssh.getPassphrase()}) {
            if (s != null && !s.isEmpty()) {
                out.add(s);
            }
        }
        return out;
    }

    /** 为 true 时同时删除登记为数据的目录；默认保留。 */
    public boolean isRemoveData() {
        return removeData;
    }

    public void setRemoveData(boolean removeData) {
        this.removeData = removeData;
    }
}
