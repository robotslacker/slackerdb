package org.slackerdb.installer.framework.response;

import jakarta.validation.Valid;

/**
 * 所有动作响应文件的基类：{@code apiVersion}、{@code action}、{@code deployment}、{@code checks}。
 *
 * <p>产品为每个动作继承它，加上自己的段。模型必须是带无参构造和 getter/setter 的可变 POJO
 * （Web 表单要直接读写字段）；数值类型用包装类，以便表达“未填写”。</p>
 */
public abstract class ActionSpec {

    @Doc("响应文件格式版本，由产品声明")
    private String apiVersion;

    @Doc("动作名称")
    private String action;

    @Valid
    @Required
    @Doc("部署信息：装在哪里")
    private DeploymentSpec deployment = new DeploymentSpec();

    @Valid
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
