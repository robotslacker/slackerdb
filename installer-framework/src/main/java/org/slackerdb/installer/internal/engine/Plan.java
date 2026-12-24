package org.slackerdb.installer.internal.engine;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.check.Check;
import org.slackerdb.installer.internal.check.ClusterCheck;
import org.slackerdb.installer.internal.check.Phase;
import org.slackerdb.installer.internal.response.DeploymentSpec;
import org.slackerdb.installer.internal.step.Step;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * 计划：要在哪些节点上做哪些检查和步骤（F-ENG-02）。
 *
 * <pre>
 * return Plan.builder()
 *     .check(Checks.installDir(dir))
 *     .step(Steps.ensureInstallDir(dir))
 *     .step(Steps.deployPayload())
 *     .build();
 * </pre>
 */
public final class Plan {

    private record PlannedStep(Step step, Predicate<String> nodes) {
    }

    private final List<Check> checks;
    private final List<ClusterCheck> clusterChecks;
    private final List<PlannedStep> steps;
    private final List<String> nodes;

    private Plan(Builder b) {
        this.checks = List.copyOf(b.checks);
        this.clusterChecks = List.copyOf(b.clusterChecks);
        this.steps = List.copyOf(b.steps);
        this.nodes = b.nodes == null ? null : List.copyOf(b.nodes);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private final List<Check> checks = new ArrayList<>();
        private final List<ClusterCheck> clusterChecks = new ArrayList<>();
        private final List<PlannedStep> steps = new ArrayList<>();
        private List<String> nodes;

        /** 每个节点都执行的检查（阶段由检查自身决定）。 */
        public Builder check(Check check) {
            checks.add(check);
            return this;
        }

        public Builder checks(Collection<? extends Check> list) {
            checks.addAll(list);
            return this;
        }

        public Builder clusterCheck(ClusterCheck check) {
            clusterChecks.add(check);
            return this;
        }

        /** 每个节点都执行的步骤。 */
        public Builder step(Step step) {
            steps.add(new PlannedStep(step, n -> true));
            return this;
        }

        /** 只在指定节点执行的步骤。 */
        public Builder stepFor(String node, Step step) {
            steps.add(new PlannedStep(step, node::equals));
            return this;
        }

        public Builder stepFor(Predicate<String> nodeFilter, Step step) {
            steps.add(new PlannedStep(step, nodeFilter));
            return this;
        }

        /** 本次要操作的节点；不调用时为部署段的全部节点（本机为 local）。 */
        public Builder nodes(List<String> nodes) {
            this.nodes = nodes;
            return this;
        }

        public Plan build() {
            return new Plan(this);
        }
    }

    public List<String> nodes(DeploymentSpec deployment) {
        return nodes != null ? nodes : deployment.targetNodes();
    }

    public List<Check> checks() {
        return checks;
    }

    public List<Check> checks(Phase phase) {
        return checks.stream().filter(c -> c.phase() == phase).toList();
    }

    public List<ClusterCheck> clusterChecks() {
        return clusterChecks;
    }

    public List<Step> stepsFor(String node) {
        return steps.stream().filter(s -> s.nodes().test(node)).map(PlannedStep::step).toList();
    }

    /** 加上额外检查后的新计划（引擎用来并入全局检查）。 */
    Plan withChecks(List<Check> extra, boolean prepend) {
        Builder b = new Builder();
        if (prepend) {
            b.checks.addAll(extra);
            b.checks.addAll(checks);
        } else {
            b.checks.addAll(checks);
            b.checks.addAll(extra);
        }
        b.clusterChecks.addAll(clusterChecks);
        b.steps.addAll(steps);
        b.nodes = nodes;
        return b.build();
    }

    /** 每个节点的步骤说明，用于摘要页与 {@code --dry-run}。 */
    public Map<String, List<String>> describe(PlanContext ctx) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (String node : nodes(ctx.deployment())) {
            PlanContext nodeCtx = ctx.forNode(node);
            List<String> lines = new ArrayList<>();
            for (Step s : stepsFor(node)) {
                String d;
                try {
                    d = s.describe(nodeCtx);
                } catch (RuntimeException e) {
                    d = s.id();
                }
                lines.add(d);
            }
            out.put(node, lines);
        }
        return out;
    }

    /** 文本形式的计划。 */
    public String render(PlanContext ctx) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, List<String>> e : describe(ctx).entrySet()) {
            sb.append(I18n.t("plan.node", e.getKey())).append('\n');
            int i = 1;
            for (String line : e.getValue()) {
                sb.append("  ").append(i++).append(' ').append(line).append('\n');
            }
        }
        return sb.toString();
    }
}
