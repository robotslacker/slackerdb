package org.slackerdb.installer.framework.ui.field;

import com.vaadin.flow.component.textfield.TextField;

/** 目标机上的绝对路径（不浏览本机文件系统：路径属于节点）。 */
public class PathField extends TextField {

    public PathField(String label) {
        super(label);
        setClearButtonVisible(true);
        setWidthFull();
        setMaxWidth("40em");
    }
}
