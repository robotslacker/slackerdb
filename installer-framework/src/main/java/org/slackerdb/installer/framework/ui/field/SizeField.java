package org.slackerdb.installer.framework.ui.field;

import com.vaadin.flow.component.textfield.TextField;
import org.slackerdb.installer.framework.config.Sizes;

/** 容量：如 {@code 512MB}、{@code 4GB}。 */
public class SizeField extends TextField {

    public SizeField(String label) {
        super(label);
        setPlaceholder("如 4GB");
        setWidth("12em");
        addValueChangeListener(e -> {
            String v = e.getValue();
            if (v == null || v.isBlank()) {
                return;
            }
            if (Sizes.parse(v) < 0) {
                setInvalid(true);
                setErrorMessage("容量格式如 512MB、4GB");
            }
        });
    }
}
