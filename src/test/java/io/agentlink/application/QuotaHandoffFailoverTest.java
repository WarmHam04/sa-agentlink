package io.agentlink.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentlink.domain.AgentCard;
import io.agentlink.domain.AgentSkill;
import io.agentlink.domain.Artifact;
import io.agentlink.domain.HandoffSnapshot;
import io.agentlink.domain.RuntimeEvent;
import io.agentlink.domain.TaskEvent;
import io.agentlink.domain.TaskNodeSpec;
import io.agentlink.domain.TaskState;
import io.agentlink.infrastructure.AgentLinkTelemetry;
import io.agentlink.infrastructure.AgentQuotaExhaustedException;
import io.agentlink.infrastructure.AgyCliRuntimeAdapter;
import io.agentlink.infrastructure.CliExecutionPolicy;
import io.agentlink.infrastructure.CodexCliRuntimeAdapter;
import io.agentlink.infrastructure.InMemoryAgentDirectory;
import io.agentlink.infrastructure.InMemoryTaskEventBus;
import io.agentlink.infrastructure.InMemoryWorkflowLeaseManager;
import io.agentlink.infrastructure.InMemoryWorkflowStore;
import io.agentlink.infrastructure.QuotaSignalClassifier;
import io.agentlink.infrastructure.WorkspaceStateInspector;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class QuotaHandoffFailoverTest {
    @TempDir
    Path workspaceRoot;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void migratesMidTaskFromCodexToAntigravityWithWorkspaceLogicalPcbAndCoolsDownCodex() throws Exception {
        Path repo = Files.createDirectories(workspaceRoot.resolve("repo"));
        initGitRepoWithFile(repo, "module.py", "STEP_1 = False\nSTEP_2 = False\n");

        var directory = new InMemoryAgentDirectory();
        directory.register(new AgentCard(
                "codex-cli", "OpenAI Codex CLI", "process://codex", "cli-jsonl-v1",
                List.of(new AgentSkill("coding", "coding")), true, 20
        ));
        directory.register(new AgentCard(
                "agy-cli", "Google Antigravity CLI", "process://agy", "cli-jsonl-v1",
                List.of(new AgentSkill("coding", "coding")), true, 35
        ));

        AtomicInteger codexCalls = new AtomicInteger();
        AtomicInteger agyCalls = new AtomicInteger();
        AtomicReference<HandoffSnapshot> receivedHandoff = new AtomicReference<>();

        AgentInvoker invoker = new AgentInvoker() {
            @Override
            public CompletionStage<Artifact> invoke(
                    AgentCard agent,
                    String taskId,
                    TaskNodeSpec task,
                    List<Artifact> inputs,
                    Consumer<RuntimeEvent> eventSink
            ) {
                return invoke(agent, taskId, task, inputs, null, eventSink);
            }

            @Override
            public CompletionStage<Artifact> invoke(
                    AgentCard agent,
                    String taskId,
                    TaskNodeSpec task,
                    List<Artifact> inputs,
                    HandoffSnapshot handoff,
                    Consumer<RuntimeEvent> eventSink
            ) {
                if (agent.id().equals("codex-cli")) {
                    codexCalls.incrementAndGet();
                    try {
                        Files.writeString(
                                repo.resolve("module.py"),
                                "STEP_1 = True\nSTEP_2 = False\n",
                                StandardCharsets.UTF_8
                        );
                    } catch (Exception e) {
                        return CompletableFuture.failedFuture(e);
                    }
                    eventSink.accept(RuntimeEvent.of("codex", "item.completed", ""));
                    return CompletableFuture.failedFuture(new AgentQuotaExhaustedException(
                            "codex",
                            "5-hour usage_limit_reached",
                            Duration.ofHours(5),
                            List.of("thread.started", "turn.started", "item.completed(file_change)"),
                            null
                    ));
                }
                agyCalls.incrementAndGet();
                receivedHandoff.set(handoff);
                try {
                    String current = Files.readString(repo.resolve("module.py"), StandardCharsets.UTF_8);
                    assertThat(current).contains("STEP_1 = True");
                    Files.writeString(
                            repo.resolve("module.py"),
                            current.replace("STEP_2 = False", "STEP_2 = True"),
                            StandardCharsets.UTF_8
                    );
                } catch (Exception e) {
                    return CompletableFuture.failedFuture(e);
                }
                return CompletableFuture.completedFuture(new Artifact(
                        UUID.randomUUID().toString(),
                        taskId,
                        task.nodeId() + "-artifact",
                        "text/markdown",
                        "completed both steps after handoff",
                        handoff == null ? Map.of("agentId", agent.id())
                                : Map.of("agentId", agent.id(), "handoffFrom", handoff.previousAgentId()),
                        Instant.now()
                ));
            }
        };

        List<TaskEvent> publishedEvents = new ArrayList<>();
        var delegateBus = new InMemoryTaskEventBus(200);
        TaskEventBus eventBus = new TaskEventBus() {
            @Override
            public TaskEvent publish(TaskEvent event) {
                TaskEvent stored = delegateBus.publish(event);
                publishedEvents.add(stored);
                return stored;
            }

            @Override
            public org.springframework.web.servlet.mvc.method.annotation.SseEmitter subscribe(String contextId, long afterOffset) {
                return delegateBus.subscribe(contextId, afterOffset);
            }
        };
        var meterRegistry = new SimpleMeterRegistry();
        var policy = new CliExecutionPolicy(workspaceRoot.toString(), Duration.ofMinutes(1), 20_000);
        var orchestrator = new WorkflowOrchestrator(
                directory, invoker, new InMemoryWorkflowStore(), eventBus, new WorkflowValidator(),
                Runnable::run, meterRegistry, new InMemoryWorkflowLeaseManager(),
                new AgentLinkTelemetry(OpenTelemetry.noop()), mock(TenantControlPlane.class),
                new WorkspaceStateInspector(policy), "node-1", Duration.ofMinutes(1), Duration.ofHours(5)
        );

        WorkflowView first = orchestrator.create(new CreateWorkflowCommand(
                "handoff-ctx-1",
                "implement feature across quota window",
                List.of(new TaskNodeSpec(
                        "implement", "coding", "complete step 1 and step 2", List.of(),
                        Map.of("workingDirectory", "repo")
                ))
        ));

        WorkflowView finished = orchestrator.get(first.contextId());
        assertThat(finished.tasks()).singleElement().satisfies(task -> {
            assertThat(task.state()).isEqualTo(TaskState.COMPLETED);
            assertThat(task.agentId()).isEqualTo("agy-cli");
            assertThat(task.artifact().metadata()).containsEntry("handoffFrom", "codex-cli");
        });
        assertThat(codexCalls).hasValue(1);
        assertThat(agyCalls).hasValue(1);
        assertThat(directory.isCoolingDown("_default", "codex-cli")).isTrue();
        assertThat(meterRegistry.counter("agentlink.task.failover").count()).isEqualTo(1.0);

        HandoffSnapshot pcb = receivedHandoff.get();
        assertThat(pcb).isNotNull();
        assertThat(pcb.previousAgentId()).isEqualTo("codex-cli");
        assertThat(pcb.completedSteps()).contains("item.completed(file_change)");
        assertThat(pcb.workspaceSummary()).contains("module.py");
        assertThat(Files.readString(repo.resolve("module.py"), StandardCharsets.UTF_8))
                .isEqualTo("STEP_1 = True\nSTEP_2 = True\n");

        assertThat(publishedEvents).extracting(TaskEvent::message).anyMatch(msg -> msg.contains("delegated to codex-cli"));
        assertThat(publishedEvents).extracting(TaskEvent::message).anyMatch(msg -> msg.contains("migrating with logical PCB to agy-cli"));
        assertThat(publishedEvents).extracting(TaskEvent::message).anyMatch(msg -> msg.contains("handoff to agy-cli from codex-cli"));

        // While codex-cli remains in its 5h cooldown window, subsequent workflows bypass it immediately.
        orchestrator.create(new CreateWorkflowCommand(
                "handoff-ctx-2",
                "follow-up task during cooldown",
                List.of(new TaskNodeSpec(
                        "follow-up", "coding", "run follow-up", List.of(),
                        Map.of("agentId", "codex-cli", "fallbackAgents", "agy-cli", "workingDirectory", "repo")
                ))
        ));
        assertThat(orchestrator.get("handoff-ctx-2").tasks()).singleElement()
                .matches(task -> task.state() == TaskState.COMPLETED && "agy-cli".equals(task.agentId()));
        assertThat(codexCalls).hasValue(1);
        assertThat(agyCalls).hasValue(2);
    }

    @Test
    void strictPinnedTaskWithoutFallbackFailsDeterministicallyWhenQuotaExhausted() {
        var directory = new InMemoryAgentDirectory();
        directory.register(new AgentCard(
                "codex-cli", "Codex", "process://codex", "1",
                List.of(new AgentSkill("coding", "coding")), true, 10
        ));
        directory.register(new AgentCard(
                "agy-cli", "Agy", "process://agy", "1",
                List.of(new AgentSkill("coding", "coding")), true, 30
        ));
        AgentInvoker invoker = (agent, taskId, task, inputs, sink) -> CompletableFuture.failedFuture(
                new AgentQuotaExhaustedException("codex", "5-hour quota exhausted", Duration.ofHours(5), List.of(), null)
        );
        var orchestrator = new WorkflowOrchestrator(
                directory, invoker, new InMemoryWorkflowStore(), new InMemoryTaskEventBus(50),
                new WorkflowValidator(), Runnable::run, new SimpleMeterRegistry(),
                new InMemoryWorkflowLeaseManager(), new AgentLinkTelemetry(OpenTelemetry.noop()),
                mock(TenantControlPlane.class), "node-1", Duration.ofMinutes(1)
        );

        WorkflowView view = orchestrator.create(new CreateWorkflowCommand(
                "strict-pin",
                "strictly pinned without fallback",
                List.of(new TaskNodeSpec("only-codex", "coding", "run", List.of(), Map.of("agentId", "codex-cli")))
        ));
        assertThat(orchestrator.get(view.contextId()).tasks()).singleElement()
                .matches(task -> task.state() == TaskState.FAILED && "codex-cli".equals(task.agentId()));
        assertThat(directory.isCoolingDown("_default", "codex-cli")).isTrue();
    }

    private void initGitRepoWithFile(Path repo, String filename, String content) throws Exception {
        runGit(repo, "init");
        runGit(repo, "config", "user.email", "test@example.com");
        runGit(repo, "config", "user.name", "AgentLink Test");
        Files.writeString(repo.resolve(filename), content, StandardCharsets.UTF_8);
        runGit(repo, "add", filename);
        runGit(repo, "commit", "-m", "init");
    }

    private void runGit(Path repo, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.add("-C");
        cmd.add(repo.toString());
        cmd.addAll(List.of(args));
        Process proc = new ProcessBuilder(cmd).start();
        assertThat(proc.waitFor()).isZero();
    }
}
