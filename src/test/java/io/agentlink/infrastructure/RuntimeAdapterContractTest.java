package io.agentlink.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentlink.application.AgentRuntimeAdapter;
import io.agentlink.domain.AgentCard;
import io.agentlink.domain.AgentSkill;
import io.agentlink.domain.Artifact;
import io.agentlink.domain.RuntimeEvent;
import io.agentlink.domain.TaskNodeSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RuntimeAdapterContractTest {
    @TempDir
    Path workspace;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void codexAdapterUsesJsonlAndExtractsFinalAgentMessage() throws Exception {
        CodexCliRuntimeAdapter adapter = new CodexCliRuntimeAdapter(
                objectMapper, policy(), Runnable::run
        );
        TaskNodeSpec task = task(Map.of("sandbox", "read-only"));

        List<String> command = adapter.command(task, "review this repo", workspace);
        assertThat(command).containsSubsequence("codex", "exec", "--json", "--ephemeral", "--sandbox", "read-only");
        assertThat(command).doesNotContain("sh", "bash", "zsh");

        AtomicReference<String> finalText = new AtomicReference<>("");
        List<RuntimeEvent> events = new ArrayList<>();
        adapter.onJsonEvent(objectMapper.readTree("""
                {"type":"item.completed","item":{"type":"agent_message","text":"review complete"}}
                """), finalText, events::add);

        assertThat(finalText.get()).isEqualTo("review complete");
        assertThat(events).extracting(RuntimeEvent::type).containsExactly("item.completed");
    }

    @Test
    void providerAdaptersDefaultToReadOnlyOrPlanModes() {
        TaskNodeSpec task = task(Map.of());
        GeminiCliRuntimeAdapter gemini = new GeminiCliRuntimeAdapter(objectMapper, policy(), Runnable::run);
        ClaudeCliRuntimeAdapter claude = new ClaudeCliRuntimeAdapter(objectMapper, policy(), Runnable::run);
        AgyCliRuntimeAdapter agy = new AgyCliRuntimeAdapter(objectMapper, policy(), Runnable::run);

        assertThat(gemini.command(task, "analyze", workspace)).containsSubsequence("--approval-mode", "plan");
        assertThat(claude.command(task, "review", workspace)).containsSubsequence("--permission-mode", "plan");
        assertThat(agy.command(task, "review", workspace)).containsSubsequence("--mode", "plan");
    }

    @Test
    void providerParsersNormalizeStreamingAndTextResults() throws Exception {
        GeminiCliRuntimeAdapter gemini = new GeminiCliRuntimeAdapter(objectMapper, policy(), Runnable::run);
        ClaudeCliRuntimeAdapter claude = new ClaudeCliRuntimeAdapter(objectMapper, policy(), Runnable::run);
        AgyCliRuntimeAdapter agy = new AgyCliRuntimeAdapter(objectMapper, policy(), Runnable::run);
        AtomicReference<String> geminiText = new AtomicReference<>("");
        AtomicReference<String> claudeText = new AtomicReference<>("");
        AtomicReference<String> agyText = new AtomicReference<>("");

        gemini.onJsonEvent(objectMapper.readTree("""
                {"type":"message","role":"assistant","content":"first "}
                """), geminiText, ignored -> { });
        gemini.onJsonEvent(objectMapper.readTree("""
                {"type":"message","role":"assistant","content":"second"}
                """), geminiText, ignored -> { });
        claude.onJsonEvent(objectMapper.readTree("""
                {"type":"result","result":"claude result"}
                """), claudeText, ignored -> { });
        agy.onJsonEvent(objectMapper.readTree("""
                {"event":"step_update","step_update":{"text":"private"}}
                """), agyText, event -> assertThat(event.message()).isEmpty());
        assertThat(agyText.get()).isEmpty();
        agy.onJsonEvent(objectMapper.readTree("""
                {"event":"result","result":{"status":"SUCCESS","response":"line one\\nline two"}}
                """), agyText, ignored -> { });
        assertThatThrownBy(() -> agy.onJsonEvent(objectMapper.readTree("""
                {"event":"result","result":{"status":"ERROR","response":"bad"}}
                """), agyText, ignored -> { })).isInstanceOf(AgentProcessException.class);

        assertThat(geminiText.get()).isEqualTo("first second");
        assertThat(claudeText.get()).isEqualTo("claude result");
        assertThat(agyText.get()).isEqualTo("line one\nline two");
    }

    @Test
    void workspacePolicyRejectsDirectoryTraversal() {
        CliExecutionPolicy policy = policy();
        TaskNodeSpec escaping = task(Map.of("workingDirectory", "../outside"));

        assertThatThrownBy(() -> policy.workingDirectory(escaping))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("escapes");
    }

    @Test
    void routingInvokerRetriesWithinConfiguredLimit() {
        AtomicInteger attempts = new AtomicInteger();
        AgentRuntimeAdapter flaky = new AgentRuntimeAdapter() {
            @Override public String runtime() { return "flaky"; }
            @Override public boolean supports(AgentCard card) { return true; }

            @Override
            public java.util.concurrent.CompletionStage<Artifact> invoke(
                    AgentCard agent,
                    String taskId,
                    TaskNodeSpec task,
                    List<Artifact> inputs,
                    java.util.function.Consumer<RuntimeEvent> eventSink
            ) {
                if (attempts.incrementAndGet() == 1) {
                    return CompletableFuture.failedFuture(new IllegalStateException("transient"));
                }
                return CompletableFuture.completedFuture(new Artifact(
                        UUID.randomUUID().toString(), taskId, "result", "text/plain", "ok", Map.of(), Instant.now()
                ));
            }
        };
        RoutingAgentInvoker invoker = new RoutingAgentInvoker(List.of(flaky));
        AgentCard card = new AgentCard(
                "test", "Test", "test://agent", "1.0", List.of(new AgentSkill("coding", "")), true, 0
        );

        Artifact result = invoker.invoke(
                card, "task", task(Map.of("maxAttempts", "2")), List.of(), ignored -> { }
        ).toCompletableFuture().join();

        assertThat(result.content()).isEqualTo("ok");
        assertThat(attempts).hasValue(2);
    }

    @Test
    void detectsQuotaTrapsWithoutRetryingSameExhaustedCoreAndBindsAgyWorkspace() throws Exception {
        String rawDiagnostic = "Error: usage_limit_reached for Bearer sk-secretToken1234567890. "
                + "You hit your 5-hour limit; try again in 4h 30m.";
        String redacted = QuotaSignalClassifier.redact(rawDiagnostic, 500);
        assertThat(redacted).doesNotContain("sk-secretToken1234567890").contains("[REDACTED]");
        assertThat(QuotaSignalClassifier.isQuotaSignal(redacted)).isTrue();
        assertThat(QuotaSignalClassifier.parseRetryAfter(redacted))
                .contains(Duration.ofHours(4).plusMinutes(30));
        assertThat(QuotaSignalClassifier.parseHttpRetryAfterHeader("180"))
                .contains(Duration.ofMinutes(3));

        CodexCliRuntimeAdapter codex = new CodexCliRuntimeAdapter(objectMapper, policy(), Runnable::run);
        AtomicReference<String> finalText = new AtomicReference<>("");
        List<String> steps = new ArrayList<>();
        codex.onJsonEvent(objectMapper.readTree("""
                {"type":"thread.started","thread_id":"t1"}
                """), finalText, steps, ignored -> { });
        codex.onJsonEvent(objectMapper.readTree("""
                {"type":"item.completed","item":{"type":"command_execution"}}
                """), finalText, steps, ignored -> { });
        assertThatThrownBy(() -> codex.onJsonEvent(objectMapper.readTree("""
                {"type":"error","error":{"code":"usage_limit_reached","message":"5-hour limit reached, resets in 2h 15m"}}
                """), finalText, steps, ignored -> { }))
                .isInstanceOf(AgentQuotaExhaustedException.class)
                .satisfies(ex -> {
                    AgentQuotaExhaustedException quota = (AgentQuotaExhaustedException) ex;
                    assertThat(quota.retryAfter()).contains(Duration.ofHours(2).plusMinutes(15));
                    assertThat(quota.completedSteps()).containsExactly("thread.started", "item.completed(command_execution)");
                });

        AgyCliRuntimeAdapter agy = new AgyCliRuntimeAdapter(objectMapper, policy(), Runnable::run);
        List<String> agyCmd = agy.command(
                task(Map.of("mode", "accept-edits")), "continue work", workspace
        );
        assertThat(agyCmd).containsSubsequence("--mode", "accept-edits", "--add-dir", workspace.toString());

        AtomicInteger quotaAttempts = new AtomicInteger();
        AgentRuntimeAdapter exhausted = new AgentRuntimeAdapter() {
            @Override public String runtime() { return "codex"; }
            @Override public boolean supports(AgentCard card) { return true; }

            @Override
            public java.util.concurrent.CompletionStage<Artifact> invoke(
                    AgentCard agent,
                    String taskId,
                    TaskNodeSpec task,
                    List<Artifact> inputs,
                    java.util.function.Consumer<RuntimeEvent> eventSink
            ) {
                quotaAttempts.incrementAndGet();
                return CompletableFuture.failedFuture(
                        new AgentQuotaExhaustedException("codex", "5h quota exhausted", Duration.ofHours(5), List.of(), null)
                );
            }
        };
        RoutingAgentInvoker invoker = new RoutingAgentInvoker(List.of(exhausted));
        AgentCard card = new AgentCard(
                "codex-cli", "Codex", "process://codex", "1.0", List.of(new AgentSkill("coding", "")), true, 0
        );
        assertThatThrownBy(() -> invoker.invoke(card, "task", task(Map.of("maxAttempts", "4")), List.of(), ignored -> { })
                .toCompletableFuture().join())
                .hasCauseInstanceOf(AgentQuotaExhaustedException.class);
        assertThat(quotaAttempts).hasValue(1);
    }

    private CliExecutionPolicy policy() {
        return new CliExecutionPolicy(workspace.toString(), Duration.ofSeconds(5), 10_000);
    }

    private TaskNodeSpec task(Map<String, String> metadata) {
        return new TaskNodeSpec("node", "coding", "instruction", List.of(), metadata);
    }

    @Test void childrenSelectOnlyTheirRuntimeModel() {
        var codex = new CodexCliRuntimeAdapter(objectMapper, policy(), Runnable::run);
        var agy = new AgyCliRuntimeAdapter(objectMapper, policy(), Runnable::run);
        var child = task(Map.of("model.codex", "m-1", "model.agy", "m-2"));
        assertThat(codex.command(child, "test", workspace)).containsSequence("--model","m-1").doesNotContain("m-2");
        assertThat(agy.command(child, "test", workspace)).containsSequence("--model","m-2").doesNotContain("m-1");
        assertThatThrownBy(() -> codex.command(task(Map.of("model.codex","--bad")), "test", workspace))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
