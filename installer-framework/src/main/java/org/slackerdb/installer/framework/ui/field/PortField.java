package org.slackerdb.installer.framework.ui.field;

import com.vaadin.flow.component.textfield.IntegerField;

/** 端口输入框：1-65535。 */
public class PortField extends IntegerField {

    public PortField(String label) {
        super(label);
        setMin(1);
        setMax(65535);
        setStepButtonsVisible(false);
        setWidth("10em");
    }
}
