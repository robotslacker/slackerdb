package org.slackerdb.installer.framework.ui.field;

import com.vaadin.flow.component.customfield.CustomField;
import com.vaadin.flow.component.textfield.TextArea;

import java.util.ArrayList;
import java.util.List;

/** 主机列表：每行一个（也接受逗号、空格分隔）。 */
public class HostListField extends CustomField<List<String>> {

    private final TextArea area = new TextArea();

    public HostListField(String label) {
        setLabel(label);
        area.setPlaceholder("每行一个主机名或 IP");
        area.setWidthFull();
        area.setMinHeight("8em");
        add(area);
        setWidthFull();
        setMaxWidth("30em");
    }

    @Override
    protected List<String> generateModelValue() {
        List<String> out = new ArrayList<>();
        for (String s : area.getValue().split("[,\\s]+")) {
            if (!s.isBlank()) {
                out.add(s.trim());
            }
        }
        return out;
    }

    @Override
    protected void setPresentationValue(List<String> value) {
        area.setValue(value == null ? "" : String.join("\n", value));
    }
}
