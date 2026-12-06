package org.slackerdb.installer.framework.ui.field;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.Composite;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.details.Details;
import com.vaadin.flow.component.formlayout.FormLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.select.Select;
import com.vaadin.flow.component.textfield.TextField;
import org.slackerdb.installer.framework.config.ParameterDef;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 参数目录编辑器（F-CFG-05）：按分组列出参数，显示说明、默认值与生效方式；只保存与默认值不同的项。
 * 直接修改传入的 {@code values}。
 */
public class ParameterGrid extends Composite<VerticalLayout> {

    private final Map<String, String> values;
    private final Map<String, Component> fields = new LinkedHashMap<>();

    /**
     * @param defs          要显示的参数
     * @param values        参数值（键为参数 key），就地修改
     * @param allowReadonly 是否允许修改“只能创建时指定”的参数（创建时 true，修改时 false）
     */
    public ParameterGrid(List<ParameterDef> defs, Map<String, String> values, boolean allowReadonly) {
        this.values = values;
        VerticalLayout root = getContent();
        root.setPadding(false);
        Map<String, FormLayout> groups = new LinkedHashMap<>();
        for (ParameterDef d : defs) {
            String g = d.getGroup() == null ? "常规" : d.getGroup();
            FormLayout form = groups.computeIfAbsent(g, k -> {
                FormLayout f = new FormLayout();
                f.setResponsiveSteps(new FormLayout.ResponsiveStep("0", 1), new FormLayout.ResponsiveStep("40em", 2));
                Details det = new Details(k, f);
                det.setOpened(groups.isEmpty());
                det.setWidthFull();
                root.add(det);
                return f;
            });
            Component c = field(d, allowReadonly);
            fields.put(d.getKey(), c);
            form.add(c);
        }
    }

    private Component field(ParameterDef d, boolean allowReadonly) {
        boolean readOnly = d.getMutability() == ParameterDef.Mutability.READONLY && !allowReadonly;
        String helper = (d.getDescription() == null ? "" : d.getDescription() + "；")
                + (d.getDefaultValue() == null ? "" : "默认 " + d.getDefaultValue() + "；")
                + (d.getMutability() == null ? "" : d.getMutability().label());
        String current = values.get(d.getKey());
        if (d.getType() == ParameterDef.Type.BOOL) {
            Checkbox cb = new Checkbox(d.displayLabel());
            cb.setValue(Boolean.parseBoolean(current != null ? current : d.getDefaultValue()));
            cb.setReadOnly(readOnly);
            cb.setTooltipText(helper);
            cb.addValueChangeListener(e -> put(d, String.valueOf(e.getValue())));
            return cb;
        }
        if (d.getType() == ParameterDef.Type.ENUM && d.getValues() != null) {
            Select<String> s = new Select<>();
            s.setLabel(d.displayLabel());
            s.setItems(d.getValues());
            s.setValue(current != null ? current : d.getDefaultValue());
            s.setHelperText(helper);
            s.setReadOnly(readOnly);
            s.addValueChangeListener(e -> put(d, e.getValue()));
            return s;
        }
        TextField t = new TextField(d.displayLabel());
        t.setValue(current == null ? "" : current);
        t.setPlaceholder(d.getDefaultValue() == null ? "" : d.getDefaultValue());
        t.setHelperText(helper);
        t.setReadOnly(readOnly);
        t.setClearButtonVisible(true);
        t.addValueChangeListener(e -> {
            String v = e.getValue() == null ? "" : e.getValue().trim();
            String err = v.isEmpty() ? null : d.validate(v);
            t.setInvalid(err != null);
            t.setErrorMessage(err);
            if (err == null) {
                put(d, v);
            }
        });
        return t;
    }

    private void put(ParameterDef d, String v) {
        if (v == null || v.isBlank() || v.equals(d.getDefaultValue())) {
            values.remove(d.getKey());
        } else {
            values.put(d.getKey(), v);
        }
    }

    /** 标出有错误的参数。 */
    public void showError(String key, String message) {
        Component c = fields.get(key);
        if (c instanceof TextField t) {
            t.setInvalid(true);
            t.setErrorMessage(message);
        } else if (c instanceof Select<?> s) {
            s.setInvalid(true);
            s.setErrorMessage(message);
        }
    }
}
