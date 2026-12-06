package org.slackerdb.installer.framework.ui.field;

import com.vaadin.flow.component.textfield.PasswordField;

/** 敏感值：可填写明文或 {@code ${env:NAME}}；明文不会写入保存的响应文件（D13）。 */
public class SecretField extends PasswordField {

    public static final String HINT = "明文不会写入保存的响应文件；也可以填写 ${env:变量名}";

    public SecretField(String label) {
        super(label);
        setHelperText(HINT);
        setRevealButtonVisible(true);
        setWidthFull();
        setMaxWidth("30em");
    }
}
