package org.slackerdb.installer.internal.response;


/**
 * 所有动作响应文件的基类：{@code apiVersion}、{@code action}、{@code deployment}、{@code checks}。
 *
 * <p>产品为每个动作继承它，加上自己的段。模型必须是带无参构造和 getter/setter 的可变 POJO
 * （Web 表单要直接读写字段）；数值类型用包装类，以便表达“未填写”。</p>
 */
public abstract class ActionSpec {

    /** 敏感值的明文（已解析 {@code ${env:}}），引擎用来给日志打码。 */
    public java.util.Set<String> secretValues(java.util.function.Function<String, String> env) {
        return java.util.Set.of();
    }

    private String apiVersion;

    private String action;

    private DeploymentSpec deployment = new DeploymentSpec();

    private ChecksSpec checks = new ChecksSpec();

    public String getApiVersion() {
        return apiVersion;
    }

    public void setApiVersion(String apiVersion) {
        this.apiVersion = apiVersion;
    }

    public String getAction() {
        return action;
    }

    public void setAction(String action) {
        this.action = action;
    }

    public DeploymentSpec getDeployment() {
        return deployment;
    }

    public void setDeployment(DeploymentSpec deployment) {
        this.deployment = deployment;
    }

    public ChecksSpec getChecks() {
        return checks;
    }

    public void setChecks(ChecksSpec checks) {
        this.checks = checks == null ? new ChecksSpec() : checks;
    }
}
