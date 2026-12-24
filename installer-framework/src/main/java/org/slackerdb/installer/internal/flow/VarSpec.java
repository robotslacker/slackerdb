package org.slackerdb.installer.internal.flow;

import org.slackerdb.installer.Field;
import org.slackerdb.installer.internal.response.ActionSpec;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** 引擎看到的“响应文件模型”：部署段由安装变量换算，其余变量原样带上（供模板与动作使用）。 */
public final class VarSpec extends ActionSpec {

    private final VariableStore vars;
    private final Map<String, Object> templateVars;

    VarSpec(VariableStore vars, Map<String, Object> templateVars) {
        this.vars = vars;
        this.templateVars = templateVars;
    }

    public VariableStore vars() {
        return vars;
    }

    /** 所有变量的有效值（已解析 {@code ${env:}}），key 为点分路径。 */
    public Map<String, Object> templateVars() {
        return templateVars;
    }

    @Override
    public Set<String> secretValues(Function<String, String> env) {
        Set<String> out = new LinkedHashSet<>();
        for (Field f : vars.defs()) {
            if (f.getType() == Field.Type.NODES) {
                for (org.slackerdb.installer.Node n : vars.getNodeList(f.getKey())) {
                    for (String s : new String[] {n.password(), n.keyPassphrase()}) {
                        String v = vars.resolve(s);
                        if (v != null && v.length() >= 3) {
                            out.add(v);
                        }
                    }
                }
                continue;
            }
            if (f.isSecret()) {
                String v = vars.getString(f.getKey());
                if (v != null && v.length() >= 3) {
                    out.add(v);
                }
            }
        }
        return out;
    }
}
