package io.agentlink.application;

import io.agentlink.domain.*;
import io.agentlink.infrastructure.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class AdaptiveSchedulerTest {
    private WorkflowOrchestrator coordinator(AgentInvoker invoker) {
        var agents = new InMemoryAgentDirectory();
        for (String id : List.of("cold", "warm")) {
            agents.register(new AgentCard(id, id, "process://" + id, "1",
                    List.of(new AgentSkill("coding", "code")), true, id.equals("cold") ? 0 : 20));
        }
        var service = new WorkflowOrchestrator(agents, invoker, new InMemoryWorkflowStore(),
                new InMemoryTaskEventBus(100), new WorkflowValidator(), Runnable::run, new SimpleMeterRegistry(),
                new InMemoryWorkflowLeaseManager(), new AgentLinkTelemetry(OpenTelemetry.noop()),
                mock(TenantControlPlane.class), "node", Duration.ofMinutes(1));
        service.schedulerSlots = 1;
        return service;
    }

    private Artifact artifact(String id) {
        return new Artifact(id, id, "output", "text/plain", "ok", Map.of(), null);
    }

    @Test void rankAndAffinityWinAgainstLexicalOrderAndLoad() {
        var calls = new ArrayList<String>();
        var blocked = new CompletableFuture<Artifact>();
        var service = coordinator((a, id, t, inputs, sink) -> {
            calls.add(t.nodeId() + "/" + a.id());
            return t.nodeId().equals("seed") ? blocked : CompletableFuture.completedFuture(artifact(id));
        });
        service.create(new CreateWorkflowCommand("dag", "priority", List.of(
                new TaskNodeSpec("a", "coding", "small", List.of(), Map.of("estimateMs", "10")),
                new TaskNodeSpec("seed", "coding", "first", List.of(), Map.of("agentId", "warm")),
                new TaskNodeSpec("child", "coding", "next", List.of("seed")),
                new TaskNodeSpec("other", "coding", "different", List.of("child"), Map.of("workingDirectory", "other"))
        )));
        assertThat(calls).containsExactly("seed/warm");
        blocked.complete(artifact("seed"));
        assertThat(calls).containsExactly("seed/warm", "child/warm", "other/cold", "a/cold");
    }

    @Test void shortLimitRetriesOnceThenMigrates() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var service = coordinator((a, id, t, inputs, sink) -> {
            calls.add(a.id());
            return a.id().equals("cold") ? CompletableFuture.failedFuture(
                    new AgentQuotaExhaustedException("codex", "limit", Duration.ofMillis(30), List.of(), null))
                    : CompletableFuture.completedFuture(artifact(id));
        });
        service.create(new CreateWorkflowCommand("retry", "retry", List.of(
                new TaskNodeSpec("job", "coding", "test", List.of()))));
        for (int i = 0; i < 200 && !service.get("retry").tasks().get(0).state().terminal(); i++) Thread.sleep(10);
        assertThat(service.get("retry").tasks().get(0).state()).isEqualTo(TaskState.COMPLETED);
        assertThat(calls).containsExactly("cold", "cold", "warm");
    }

    @Test void cancelledWaitDoesNotRelaunch() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var service = coordinator((a, id, t, inputs, sink) -> {
            calls.add(a.id());
            return CompletableFuture.failedFuture(new AgentQuotaExhaustedException(
                    "codex", "limit", Duration.ofMillis(80), List.of(), null));
        });
        service.create(new CreateWorkflowCommand("cancel", "cancel", List.of(
                new TaskNodeSpec("job", "coding", "test", List.of()))));
        service.cancel("cancel");
        Thread.sleep(160);
        assertThat(calls).containsExactly("cold");
    }

    @Test void fileNameIsNotAQuotaSignal() {
        assertThat(QuotaSignalClassifier.isQuotaSignal("FileNotFoundError: rate_limiter.py")).isFalse();
        assertThat(QuotaSignalClassifier.isQuotaSignal("rate_limit")).isTrue();
        assertThat(QuotaSignalClassifier.isQuotaSignal("rate limited")).isTrue();
    }

    @Test void syntheticPairedInterruptions() {
        // Estimates deliberately differ from realized cost. No provider calls.
        var rng = new Random(42);
        long immediate = 0, alwaysWait = 0, adaptive = 0;
        int waits = 0;
        for (int i = 0; i < 1000; i++) {
            long reset = rng.nextInt(20000) + 1;
            long restore = rng.nextInt(12000) + 1000;
            long staying = 10000 + reset, moving = 10000 + restore;
            boolean wait = AdaptiveScheduler.waitPreferred(reset, 10000, moving + rng.nextInt(4001) - 2000);
            if (wait) waits++;
            immediate += moving;
            alwaysWait += staying;
            adaptive += wait ? staying : moving;
        }
        System.out.printf("Synthetic n=1000 waits=%d totalMs immediate=%d wait=%d adaptive=%d%n",
                waits, immediate, alwaysWait, adaptive);
        assertThat(adaptive).isLessThan(Math.min(immediate, alwaysWait));
        assertThat(AdaptiveScheduler.waitPreferred(31000, 1, 90000)).isFalse();
    }
}
