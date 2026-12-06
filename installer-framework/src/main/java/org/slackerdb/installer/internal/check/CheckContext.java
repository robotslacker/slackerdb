package org.slackerdb.installer.internal.check;

import org.slackerdb.installer.internal.InstallerRuntime;
import org.slackerdb.installer.internal.engine.NodeContext;
import org.slackerdb.installer.internal.engine.NodeLog;
import org.slackerdb.installer.internal.response.ActionSpec;
import org.slackerdb.installer.internal.target.Target;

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
