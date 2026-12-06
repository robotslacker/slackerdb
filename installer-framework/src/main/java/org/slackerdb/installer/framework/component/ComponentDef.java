package org.slackerdb.installer.framework.component;

import java.util.ArrayList;
import java.util.List;

/**
 * 组件清单中的一项。有 {@code children} 的是分组节点（只用于界面分层），不能带 payload/依赖/必选。
 */
public class ComponentDef {

    private String id;
    private String name;
    private String description;
    private Boolean required = false;
    private List<String> dependsOn = new ArrayList<>();
    /** 适用平台；为空表示所有平台。 */
    private List<String> platforms = new ArrayList<>();
    /** 适用角色；为空表示所有节点。 */
    private List<String> roles = new ArrayList<>();
    /** 属于本组件的文件（相对安装目录的匹配规则）。 */
    private List<String> payload = new ArrayList<>();
    private List<ComponentDef> children = new ArrayList<>();

    public boolean isGroup() {
        return children != null && !children.isEmpty();
    }

    public boolean appliesTo(String platformId) {
        return platforms == null || platforms.isEmpty() || platformId == null || platforms.contains(platformId);
    }

    public String label() {
        return name == null || name.isBlank() ? id : name;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public boolean isRequired() {
        return Boolean.TRUE.equals(required);
    }

    public void setRequired(Boolean required) {
        this.required = required;
    }

    public List<String> getDependsOn() {
        return dependsOn;
    }

    public void setDependsOn(List<String> dependsOn) {
        this.dependsOn = dependsOn;
    }

    public List<String> getPlatforms() {
        return platforms;
    }

    public void setPlatforms(List<String> platforms) {
        this.platforms = platforms;
    }

    public List<String> getRoles() {
        return roles;
    }

    public void setRoles(List<String> roles) {
        this.roles = roles;
    }

    public List<String> getPayload() {
        return payload;
    }

    public void setPayload(List<String> payload) {
        this.payload = payload;
    }

    public List<ComponentDef> getChildren() {
        return children;
    }

    public void setChildren(List<ComponentDef> children) {
        this.children = children;
    }
}
