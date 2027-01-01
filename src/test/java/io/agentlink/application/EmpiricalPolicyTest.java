package io.agentlink.application;

import io.agentlink.domain.*;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static io.agentlink.application.AdaptiveScheduler.Policy.*;
import static org.assertj.core.api.Assertions.assertThat;

class EmpiricalPolicyTest {
    private final AgentCard card = new AgentCard("agent", "agent", "local://agent", "1",
            List.of(new AgentSkill("coding", "code")), true, 0);

    @Test void medianIsBoundedAndScoped() {
        var history = new LatencyHistory();
        for (long ms : List.of(1L, 300L)) history.record("a", "x", "s", ms);
        assertThat(history.predict("a", "x", "s", 99)).isEqualTo(99);
        history.record("a", "x", "s", 90000);
        assertThat(history.predict("a", "x", "s", 99)).isEqualTo(300);
        history.record("a", "x", "s", 500);
        assertThat(history.predict("a", "x", "s", 99)).isEqualTo(400);
        assertThat(history.predict("b", "x", "s", 99)).isEqualTo(99);
        assertThat(history.predict("a", "y", "s", 99)).isEqualTo(99);
        assertThat(history.predict("a", "x", "review", 99)).isEqualTo(99);
        for (int i = 0; i < 21; i++) history.record("a", "x", "s", 42);
        assertThat(history.predict("a", "x", "s", 99)).isEqualTo(42);
    }

    @Test void canDisableHistoryOrFreezePrediction() {
        var history = new LatencyHistory();
        var w = new Workflow("w", "goal", List.of(
                new TaskNodeSpec("x", "coding", "fix", List.of()),
                new TaskNodeSpec("y", "coding", "fix", List.of(), Map.of("calibratedMs.agent", "555"))));
        for (int i = 0; i < 3; i++) history.record(w.tenantId(), "agent", "coding", 333);
        assertThat(AdaptiveScheduler.cost(w, w.task("x"), card, true, FULL, history)).isEqualTo(333);
        assertThat(AdaptiveScheduler.cost(w, w.task("y"), card, true, FULL, history)).isEqualTo(555);
        assertThat(AdaptiveScheduler.cost(w, w.task("y"), card, true, NO_HISTORY, history)).isEqualTo(10000);
    }

    @Test void fileAndTextOverlapIncludeAncestorsButSkipUnrelatedBranches() {
        var w = new Workflow("w", "goal", List.of(
                new TaskNodeSpec("root", "coding", "fix api", List.of(), Map.of("files", "a,b")),
                new TaskNodeSpec("parent", "coding", "test", List.of("root")),
                new TaskNodeSpec("other", "coding", "fix api", List.of(), Map.of("files", "a")),
                new TaskNodeSpec("child", "coding", "fix api", List.of("parent"), Map.of("files", "a")),
                new TaskNodeSpec("sep", "coding", "fix api", List.of("parent"), Map.of("files", "a", "workingDirectory", "new"))));
        w.task("root").assign("agent");
        w.task("other").assign("agent");
        assertThat(AdaptiveScheduler.affinity(w, w.task("child"), card, FULL)).isEqualTo(33);
        assertThat(AdaptiveScheduler.affinity(w, w.task("child"), card, LEGACY)).isZero();
        assertThat(AdaptiveScheduler.affinity(w, w.task("child"), card, NO_AFFINITY)).isZero();
        assertThat(AdaptiveScheduler.affinity(w, w.task("sep"), card, FULL)).isZero();
    }

    @Test void overlapCanReversePlacementWhenRestartCostExceedsTheSpeedGap() {
        var alt = new AgentCard("alt", "alt", "local://alt", "1", card.skills(), true, 0);
        var history = new LatencyHistory();
        var w = new Workflow("w", "goal", List.of(
                new TaskNodeSpec("root", "coding", "fix api", List.of(), Map.of("files", "a,b")),
                new TaskNodeSpec("child", "coding", "fix api", List.of("root"),
                        Map.of("files", "a,b", "calibratedMs.agent", "12000", "calibratedMs.alt", "10000"))));
        w.task("root").assign("agent");
        var t = w.task("child");
        assertThat(AdaptiveScheduler.cost(w, t, card, false, FULL, history))
                .isLessThan(AdaptiveScheduler.cost(w, t, alt, false, FULL, history));
        assertThat(AdaptiveScheduler.cost(w, t, card, false, NO_AFFINITY, history))
                .isGreaterThan(AdaptiveScheduler.cost(w, t, alt, false, NO_AFFINITY, history));
    }

    @Test void rankAblationRetainsTheSameSlotBudget() {
        var w = new Workflow("w", "goal", List.of(
                new TaskNodeSpec("root", "coding", "start", List.of()),
                new TaskNodeSpec("child", "coding", "finish", List.of("root"))));
        assertThat(new AdaptiveScheduler(w, 2, Runnable::run, FULL).priority(w.task("root"))).isEqualTo(20000);
        assertThat(new AdaptiveScheduler(w, 2, Runnable::run, NO_RANK).priority(w.task("root"))).isZero();
    }
}
