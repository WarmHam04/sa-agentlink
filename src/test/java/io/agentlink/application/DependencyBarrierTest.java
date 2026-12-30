package io.agentlink.application;

import io.agentlink.domain.*;
import io.agentlink.infrastructure.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class DependencyBarrierTest {
    private final Map<String, CompletableFuture<Artifact>> running = new HashMap<>();
    private final Map<String, List<Artifact>> received = new HashMap<>();
    private final AgentInvoker invoker = (agent, taskId, node, inputs, sink) -> {
        received.put(node.nodeId(), inputs);
        return running.computeIfAbsent(node.nodeId(), ignored -> new CompletableFuture<>());
    };

    private WorkflowOrchestrator start() {
        var directory = new InMemoryAgentDirectory();
        directory.register(new AgentCard("worker", "Worker", "local://worker", "1",
                List.of(new AgentSkill("test", "")), true, 0));
        var service = new WorkflowOrchestrator(directory, invoker, new InMemoryWorkflowStore(),
                new InMemoryTaskEventBus(100), new WorkflowValidator(), Runnable::run,
                new SimpleMeterRegistry(), new InMemoryWorkflowLeaseManager(),
                new AgentLinkTelemetry(OpenTelemetry.noop()), mock(TenantControlPlane.class),
                "test", Duration.ofMinutes(1));
        service.create(new CreateWorkflowCommand("graph", "combine", List.of(
                new TaskNodeSpec("a", "test", "first", List.of()),
                new TaskNodeSpec("b", "test", "second", List.of()),
                new TaskNodeSpec("merge", "test", "combine", List.of("a", "b")))));
        return service;
    }

    private Artifact result(String name) {
        return new Artifact(name, name, name, "text/plain", name, Map.of(), Instant.now());
    }

    @Test
    void bothRootsStartBeforeEitherCompletesAndInputsFollowDependencyOrder() {
        start();
        assertThat(running.keySet()).containsExactlyInAnyOrder("a", "b");
        running.get("b").complete(result("b"));
        assertThat(running).doesNotContainKey("merge");
        running.get("a").complete(result("a"));
        assertThat(received.get("merge")).extracting(Artifact::name).containsExactly("a", "b");
        running.get("merge").complete(result("done"));
    }

    @Test
    void cancelPreventsLateResultsAndDependencyCallbacksFromReopeningTasks() {
        var service = start();
        service.cancel("graph");
        running.get("a").complete(result("late"));
        running.get("b").completeExceptionally(new IllegalStateException("late failure"));
        assertThat(running).doesNotContainKey("merge");
        assertThat(service.get("graph").tasks())
                .allMatch(t -> t.state() == TaskState.CANCELED && t.artifact() == null);
    }
}
