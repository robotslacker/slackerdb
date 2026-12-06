package org.slackerdb.installer.framework.check;

import org.slackerdb.installer.framework.InstallerRuntime;
import org.slackerdb.installer.framework.engine.NodeContext;
import org.slackerdb.installer.framework.engine.NodeLog;
import org.slackerdb.installer.framework.response.ActionSpec;
import org.slackerdb.installer.framework.target.Target;

/** 检查项的上下文。PRE 阶段只能读，不能修改目标机。 */
public class CheckContext extends NodeContext {

    private final Phase phase;

    public CheckContext(InstallerRuntime runtime, ActionSpec spec, Target target, NodeLog log, Phase phase) {
        super(runtime, spec, target, log);
        this.phase = phase;
    }

    public Phase phase() {
        return phase;
    }
}
