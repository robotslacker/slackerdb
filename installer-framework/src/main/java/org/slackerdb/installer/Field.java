package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * 页面上的一个输入项，同时也是响应文件里的一个变量。由页面的 {@code addXxxField} 创建，可以链式设置：
 *
 * <pre>
 * addPortField("db.port", "服务端口").defaultValue(4309).help("客户端连接用");
 * addDirectoryField("db.dataDir", "数据目录").dataDirectory();
 * addPasswordField("db.adminPassword", "管理员密码");
 * addTextField("db.name", "库名").optional().visibleWhen(v -&gt; v.getBool("db.createDefault"));
 * </pre>
 *
 * <p>值字段默认必填（有默认值时自然满足）；用 {@link #optional()} 改为可选。</p>
 */
public final class Field {

    public enum Type {
        TEXT, TEXTAREA, INTEGER, PORT, BOOLEAN, CHOICE, DIRECTORY, FILE, SIZE, PASSWORD, LIST,
        /** 节点列表，每一项是 {@link Node}（主机、操作系统、登录、程序目录）。 */
        NODES,
        /** 选中的节点和每个节点上的目录，每一项是 {@link NodeDirs}。 */
        NODE_DIRS,
        /** 一段说明文字，不是变量。 */
        LABEL,
        /** 小标题，不是变量。 */
        SECTION,
        /** 按钮（如“测试连接”），不是变量；终端模式不使用。 */
        BUTTON
    }

    private final String key;
    private final String label;
    private final Type type;
    private Object defaultValue;
    private boolean required;
    private String help;
    private String placeholder;
    private boolean dataDirectory;
    private java.util.function.Supplier<java.util.List<String>> nodes;
    private boolean readOnly;
    private boolean saved = true;
    private Integer min;
    private Integer max;
    private Predicate<Variables> visibleWhen;
    private final Map<String, String> choices = new LinkedHashMap<>();
    private final Map<String, String> aliases = new LinkedHashMap<>();
    private final Map<String, Supplier<String>> unavailable = new LinkedHashMap<>();
    private Supplier<Result> handler;

    Field(String key, String label, Type type) {
        this.key = key;
        this.label = label;
        this.type = type;
        this.required = type != Type.BOOLEAN && isValue();
        if (type == Type.PORT) {
            min = 1;
            max = 65535;
        }
    }

    /** 默认值：用户没有填写、响应文件也没有给出时使用。 */
    public Field defaultValue(Object value) {
        this.defaultValue = value;
        return this;
    }

    /**
     * 按需计算的默认值：每次取默认值时调用（例如按目标机是不是 Windows 给出不同的目录）。
     */
    public Field defaultValueFrom(java.util.function.Supplier<?> supplier) {
        this.defaultValue = supplier;
        return this;
    }

    /** 必填（值字段的默认设置）。 */
    public Field required() {
        this.required = true;
        return this;
    }

    /** 可以不填。 */
    public Field optional() {
        this.required = false;
        return this;
    }

    /** 字段下方的说明文字；也会写进响应文件样例的注释。 */
    public Field help(String text) {
        this.help = text;
        return this;
    }

    public Field placeholder(String text) {
        this.placeholder = text;
        return this;
    }

    /**
     * 声明这是<b>数据目录</b>（红线）：安装时自动创建；框架在任何情况下（包括失败回滚）都不会删除或移动它。
     * 只对目录字段有意义。
     */
    public Field dataDirectory() {
        this.dataDirectory = true;
        return this;
    }

    /**
     * 只用于这些节点（数据目录只在它们上面检查和创建）；返回空列表表示全部节点。
     */
    public Field onlyOnNodes(java.util.function.Supplier<java.util.List<String>> nodes) {
        this.nodes = nodes;
        return this;
    }

    /** 只读显示。 */
    public Field readOnly() {
        this.readOnly = true;
        return this;
    }

    /** 不写入保存的响应文件（只在本次向导中使用）。 */
    public Field notSaved() {
        this.saved = false;
        return this;
    }

    /** 整数取值范围。 */
    public Field range(int min, int max) {
        this.min = min;
        this.max = max;
        return this;
    }

    /** 只有条件成立时才显示、才校验（如：勾选了某个复选框）。 */
    public Field visibleWhen(Predicate<Variables> condition) {
        this.visibleWhen = condition;
        return this;
    }

    /** 选项字段的一个选项：值写入响应文件，标签显示给用户。 */
    /** 添加选项，显示文字取消息 {@code <字段key>.<value>}，没有定义时显示 value 本身。 */
    public Field choice(String value) {
        String k = getKey() + "." + value;
        return choice(value, I18n.has(k) ? I18n.t(k) : value);
    }

    public Field choice(String value, String label) {
        choices.put(value, label);
        return this;
    }

    /** 选项的旧写法：响应文件里写 {@code old} 时当作 {@code value}，之后保存的响应文件写 {@code value}。 */
    public Field alias(String old, String value) {
        aliases.put(old, value);
        return this;
    }

    /**
     * 某个选项有时不能选（例如安装包里没有带它需要的文件）：{@code reason} 返回原因，可以选时返回 null。
     * 界面上不能选中它并显示原因；响应文件选了它时报告原因。
     */
    public Field unavailableWhen(String value, Supplier<String> reason) {
        unavailable.put(value, reason);
        return this;
    }

    /** 选项不能选的原因；可以选时为 null。 */
    public String unavailableReason(String value) {
        Supplier<String> r = unavailable.get(value);
        return r == null ? null : r.get();
    }

    /** 选项的现行写法；不是旧写法时原样返回。 */
    public String canonical(String value) {
        return aliases.getOrDefault(value, value);
    }

    Field handler(Supplier<Result> h) {
        this.handler = h;
        return this;
    }

    /** 点按钮时执行的操作（只有 BUTTON 有）。 */
    public Supplier<Result> getHandler() {
        return handler;
    }

    public String getKey() {
        return key;
    }

    public String getLabel() {
        return label;
    }

    public Type getType() {
        return type;
    }

    public Object getDefaultValue() {
        if (defaultValue instanceof java.util.function.Supplier<?> s) {
            return s.get();
        }
        return defaultValue;
    }

    public boolean isRequired() {
        return required;
    }

    public String getHelp() {
        return help;
    }

    public String getPlaceholder() {
        return placeholder;
    }

    /** 是否用于这个节点，见 {@link #onlyOnNodes}。 */
    public boolean appliesTo(String node) {
        java.util.List<String> only = nodes == null ? java.util.List.of() : nodes.get();
        return only.isEmpty() || only.contains(node);
    }

    public boolean isDataDirectory() {
        return dataDirectory;
    }

    public boolean isReadOnly() {
        return readOnly;
    }

    public boolean isSaved() {
        return saved;
    }

    public boolean isSecret() {
        return type == Type.PASSWORD;
    }

    /** 是变量（LABEL、SECTION、BUTTON 不是）。 */
    public boolean isValue() {
        return type != Type.LABEL && type != Type.SECTION && type != Type.BUTTON;
    }

    public Integer getMin() {
        return min;
    }

    public Integer getMax() {
        return max;
    }

    public Map<String, String> getChoices() {
        return Map.copyOf(choices).isEmpty() ? Map.of() : new LinkedHashMap<>(choices);
    }

    /** 有显示条件（{@link #visibleWhen}）。 */
    public boolean isConditional() {
        return visibleWhen != null;
    }

    public boolean isVisible(Variables vars) {
        if (visibleWhen == null) {
            return true;
        }
        try {
            return visibleWhen.test(vars);
        } catch (RuntimeException e) {
            return true;
        }
    }
}
