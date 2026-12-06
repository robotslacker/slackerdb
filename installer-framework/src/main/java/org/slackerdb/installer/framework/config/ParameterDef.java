package org.slackerdb.installer.framework.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 参数目录中的一项（{@code parameters.yaml}）。 */
public class ParameterDef {

    public enum Type { STRING, INT, SIZE, BOOL, ENUM, PATH }

    public enum Mutability {
        /** 只读：创建后不能修改（如存储配置）。 */
        READONLY("只读"),
        /** 修改后需要重启服务生效。 */
        RESTART("重启生效"),
        /** 在线生效。 */
        ONLINE("在线生效");

        private final String label;

        Mutability(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    private String key;
    private String label;
    private Type type = Type.STRING;
    private Long min;
    private Long max;
    private List<String> values = new ArrayList<>();
    private Mutability mutability = Mutability.RESTART;
    private String group;
    private String description;
    /** 适用范围标签（如数据库类型）；为空表示都适用。 */
    private List<String> appliesTo = new ArrayList<>();
    private String defaultValue;

    /** 校验取值；合法返回 null，否则返回中文说明。空值视为“不设置”，总是合法。 */
    public String validate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String v = value.trim();
        switch (type) {
            case INT -> {
                long n;
                try {
                    n = Long.parseLong(v);
                } catch (NumberFormatException e) {
                    return "应为整数";
                }
                return range(n, v);
            }
            case SIZE -> {
                long n = Sizes.parse(v);
                if (n < 0) {
                    return "应为容量，例如 512M、8G";
                }
                return range(n, v);
            }
            case BOOL -> {
                String l = v.toLowerCase(Locale.ROOT);
                return l.equals("true") || l.equals("false") ? null : "应为 true 或 false";
            }
            case ENUM -> {
                for (String allowed : values) {
                    if (allowed.equalsIgnoreCase(v)) {
                        return null;
                    }
                }
                return "应为 " + String.join(" / ", values);
            }
            case PATH -> {
                return v.contains("\n") ? "路径不能换行" : null;
            }
            default -> {
                return null;
            }
        }
    }

    private String range(long n, String raw) {
        if (min != null && n < min) {
            return "不能小于 " + (type == Type.SIZE ? Sizes.human(min) : min);
        }
        if (max != null && n > max) {
            return "不能大于 " + (type == Type.SIZE ? Sizes.human(max) : max);
        }
        return null;
    }

    public boolean appliesTo(String tag) {
        return appliesTo == null || appliesTo.isEmpty() || tag == null || appliesTo.contains(tag);
    }

    public String displayLabel() {
        return label == null || label.isBlank() ? key : label;
    }

    public String getKey() {
        return key;
    }

    public void setKey(String key) {
        this.key = key;
    }

    public String getLabel() {
        return label;
    }

    public void setLabel(String label) {
        this.label = label;
    }

    public Type getType() {
        return type;
    }

    public void setType(Type type) {
        this.type = type;
    }

    public Long getMin() {
        return min;
    }

    public void setMin(Long min) {
        this.min = min;
    }

    public Long getMax() {
        return max;
    }

    public void setMax(Long max) {
        this.max = max;
    }

    public List<String> getValues() {
        return values;
    }

    public void setValues(List<String> values) {
        this.values = values;
    }

    public Mutability getMutability() {
        return mutability;
    }

    public void setMutability(Mutability mutability) {
        this.mutability = mutability;
    }

    public String getGroup() {
        return group;
    }

    public void setGroup(String group) {
        this.group = group;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public List<String> getAppliesTo() {
        return appliesTo;
    }

    public void setAppliesTo(List<String> appliesTo) {
        this.appliesTo = appliesTo;
    }

    public String getDefaultValue() {
        return defaultValue;
    }

    public void setDefaultValue(String defaultValue) {
        this.defaultValue = defaultValue;
    }
}
