package org.slackerdb.installer.framework.ui;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.HasHelper;
import com.vaadin.flow.component.HasLabel;
import com.vaadin.flow.component.HasValidation;
import com.vaadin.flow.component.HasValue;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.formlayout.FormLayout;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.radiobutton.RadioButtonGroup;
import com.vaadin.flow.component.select.Select;
import com.vaadin.flow.component.textfield.IntegerField;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.component.textfield.TextField;
import org.slackerdb.installer.framework.config.ParameterDef;
import org.slackerdb.installer.framework.response.Doc;
import org.slackerdb.installer.framework.response.FieldError;
import org.slackerdb.installer.framework.response.SpecPaths;
import org.slackerdb.installer.framework.response.ValidationErrors;
import org.slackerdb.installer.framework.ui.field.HostListField;
import org.slackerdb.installer.framework.ui.field.ParameterGrid;
import org.slackerdb.installer.framework.ui.field.PathField;
import org.slackerdb.installer.framework.ui.field.PortField;
import org.slackerdb.installer.framework.ui.field.SecretField;
import org.slackerdb.installer.framework.ui.field.SizeField;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 按响应文件路径绑定的表单（F-WEB-05）。字段的值直接读写 {@code ctx.spec()}；
 * 字段的说明默认取模型字段上的 {@link Doc}。
 *
 * <pre>
 * PageForm form = ctx.form();
 * form.port("demo.port", "服务端口");
 * form.secret("demo.adminPassword", "管理员密码");
 * return form.component();
 * </pre>
 */
public final class PageForm {

    private final PageContext ctx;
    private final FormLayout layout = new FormLayout();
    private final Div errorBox = new Div();
    private final VerticalLayout root = new VerticalLayout(errorBox, layout);
    private final Map<String, HasValidation> fields = new LinkedHashMap<>();
    private final Map<String, ParameterGrid> grids = new LinkedHashMap<>();

    PageForm(PageContext ctx) {
        this.ctx = ctx;
        root.setPadding(false);
        root.setSpacing(true);
        errorBox.getStyle().set("color", "var(--lumo-error-text-color, #c62828)");
        errorBox.setVisible(false);
        layout.setResponsiveSteps(new FormLayout.ResponsiveStep("0", 1));
        layout.setMaxWidth("48em");
    }

    /** 表单（含顶部错误区）。 */
    public Component component() {
        showErrors(ctx.errors());
        return root;
    }

    public FormLayout layout() {
        return layout;
    }

    /** 加入任意组件（说明文字、按钮等）。 */
    public PageForm add(Component... components) {
        layout.add(components);
        return this;
    }

    public TextField text(String path, String label) {
        return bind(path, new TextField(label), v -> v == null ? "" : String.valueOf(v), v -> v);
    }

    public TextArea textArea(String path, String label) {
        TextArea a = new TextArea(label);
        a.setWidthFull();
        return bind(path, a, v -> v == null ? "" : String.valueOf(v), v -> v);
    }

    public IntegerField integer(String path, String label) {
        IntegerField f = new IntegerField(label);
        f.setStepButtonsVisible(false);
        f.setWidth("12em");
        return bind(path, f, v -> v == null ? null : ((Number) v).intValue(), v -> v);
    }

    public PortField port(String path, String label) {
        return bind(path, new PortField(label), v -> v == null ? null : ((Number) v).intValue(), v -> v);
    }

    public PathField path(String path, String label) {
        return bind(path, new PathField(label), v -> v == null ? "" : String.valueOf(v), v -> v);
    }

    public SecretField secret(String path, String label) {
        SecretField f = new SecretField(label);
        bind(path, f, v -> v == null ? "" : String.valueOf(v), v -> v);
        // @Doc 不覆盖敏感值提示
        f.setHelperText(SecretField.HINT);
        return f;
    }

    public SizeField size(String path, String label) {
        return bind(path, new SizeField(label), v -> v == null ? "" : String.valueOf(v), v -> v);
    }

    public HostListField hosts(String path, String label) {
        return bind(path, new HostListField(label), v -> {
            List<String> out = new ArrayList<>();
            if (v instanceof List<?> l) {
                l.forEach(x -> out.add(String.valueOf(x)));
            }
            return out;
        }, v -> v);
    }

    /** 下拉选择；{@code options} 为 取值 → 显示文字。字段可以是 String 或枚举（取值写枚举名）。 */
    public Select<String> select(String path, String label, Map<String, String> options) {
        Select<String> s = new Select<>();
        s.setLabel(label);
        s.setItems(new ArrayList<>(options.keySet()));
        s.setItemLabelGenerator(k -> options.getOrDefault(k, k));
        return bind(path, s, v -> v == null ? null : (v instanceof Enum<?> e ? e.name() : String.valueOf(v)), v -> v);
    }

    /** 单选；{@code options} 为 取值 → 显示文字。值改变后刷新页面（用于切换显示内容）。 */
    public RadioButtonGroup<String> radio(String path, String label, Map<String, String> options,
                                          boolean refreshOnChange) {
        RadioButtonGroup<String> r = new RadioButtonGroup<>(label);
        r.setItems(new ArrayList<>(options.keySet()));
        r.setItemLabelGenerator(k -> options.getOrDefault(k, k));
        bind(path, r, v -> v == null ? null : (v instanceof Enum<?> e ? e.name() : String.valueOf(v)), v -> v);
        if (refreshOnChange) {
            r.addValueChangeListener(e -> {
                if (e.isFromClient()) {
                    ctx.refresh();
                }
            });
        }
        return r;
    }

    public Checkbox checkbox(String path, String label) {
        Checkbox c = new Checkbox(label);
        Object v = SpecPaths.get(ctx.spec(), path);
        c.setValue(Boolean.TRUE.equals(v));
        c.addValueChangeListener(e -> SpecPaths.set(ctx.spec(), path, e.getValue()));
        return c;
    }

    /** 参数目录编辑器，绑定到 {@code Map<String, String>} 字段。 */
    @SuppressWarnings("unchecked")
    public ParameterGrid parameters(String path, List<ParameterDef> defs, boolean allowReadonly) {
        Object v = SpecPaths.get(ctx.spec(), path);
        Map<String, String> values;
        if (v instanceof Map<?, ?> m) {
            values = (Map<String, String>) m;
        } else {
            values = new LinkedHashMap<>();
            SpecPaths.set(ctx.spec(), path, values);
            values = (Map<String, String>) SpecPaths.get(ctx.spec(), path);
        }
        ParameterGrid g = new ParameterGrid(defs, values, allowReadonly);
        grids.put(path, g);
        layout.add(g);
        return g;
    }

    private <V, C extends Component & HasValue<?, V> & HasValidation> C bind(String path, C field,
                                                                         Function<Object, V> toUi,
                                                                         Function<V, Object> toModel) {
        Object current = SpecPaths.get(ctx.spec(), path);
        V ui = toUi.apply(current);
        if (ui != null) {
            field.setValue(ui);
        }
        SpecPaths.field(ctx.spec().getClass(), path).ifPresent(f -> {
            Doc doc = f.getAnnotation(Doc.class);
            if (doc != null && field instanceof HasHelper h) {
                h.setHelperText(doc.value());
            }
        });
        if (field instanceof HasLabel l && (l.getLabel() == null || l.getLabel().isEmpty())) {
            l.setLabel(path);
        }
        field.addValueChangeListener(e -> {
            try {
                SpecPaths.set(ctx.spec(), path, toModel.apply(e.getValue()));
                field.setInvalid(false);
            } catch (RuntimeException ex) {
                field.setInvalid(true);
                field.setErrorMessage(ex.getMessage());
            }
        });
        fields.put(path, field);
        layout.add(field);
        return field;
    }

    /** 标出错误：有对应字段的标在字段上，其余显示在表单顶部。 */
    public void showErrors(ValidationErrors errors) {
        for (HasValidation f : fields.values()) {
            f.setInvalid(false);
        }
        List<String> loose = new ArrayList<>();
        for (FieldError e : errors.all()) {
            HasValidation f = fieldFor(e.path());
            String gridKey = gridKey(e.path());
            if (f != null) {
                f.setInvalid(true);
                f.setErrorMessage(e.message());
            } else if (gridKey != null) {
                grids.get(gridKey.substring(0, gridKey.indexOf('\n'))).showError(gridKey.substring(gridKey.indexOf('\n') + 1),
                        e.message());
            } else {
                loose.add((e.path().isEmpty() ? "" : e.path() + "：") + e.message());
            }
        }
        errorBox.removeAll();
        loose.forEach(l -> errorBox.add(new Div(l)));
        errorBox.setVisible(!loose.isEmpty());
    }

    private HasValidation fieldFor(String path) {
        for (Map.Entry<String, HasValidation> f : fields.entrySet()) {
            String p = f.getKey();
            if (path.equals(p) || path.startsWith(p + ".") || path.startsWith(p + "[")) {
                return f.getValue();
            }
        }
        return null;
    }

    private String gridKey(String path) {
        for (String p : grids.keySet()) {
            if (path.startsWith(p + ".")) {
                return p + "\n" + path.substring(p.length() + 1);
            }
        }
        return null;
    }
}
