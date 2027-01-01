package io.agentlink.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentlink.application.AgentRuntimeAdapter;
import io.agentlink.domain.AgentCard;
import io.agentlink.domain.Artifact;
import io.agentlink.domain.HandoffSnapshot;
import io.agentlink.domain.RuntimeEvent;
import io.agentlink.domain.TaskNodeSpec;
import org.springframework.beans.factory.annotation.Qualifier;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

public abstract class AbstractCliRuntimeAdapter implements AgentRuntimeAdapter {
    private static final int MAX_STDERR_TAIL_CHARS = 2_048;
    private static final int MAX_STEP_BREADCRUMBS = 12;

    private final ObjectMapper objectMapper;
    private final CliExecutionPolicy policy;
    private final Executor executor;
    private final ConcurrentMap<String, Process> activeProcesses = new ConcurrentHashMap<>();

    protected AbstractCliRuntimeAdapter(
            ObjectMapper objectMapper,
            CliExecutionPolicy policy,
            @Qualifier("agentProcessExecutor") Executor executor
    ) {
        this.objectMapper = objectMapper;
        this.policy = policy;
        this.executor = executor;
    }

    @Override
    public boolean supports(AgentCard card) {
        return card.endpoint().equalsIgnoreCase("process://" + runtime());
    }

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
        return CompletableFuture.supplyAsync(
                () -> executeProcess(agent, taskId, task, inputs, handoff, eventSink), executor
        );
    }

    @Override
    public boolean cancel(String taskId) {
        Process process = activeProcesses.get(taskId);
        if (process == null) {
            return false;
        }
        process.destroy();
        try {
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
        return true;
    }

    private Artifact executeProcess(
            AgentCard agent,
            String taskId,
            TaskNodeSpec task,
            List<Artifact> inputs,
            HandoffSnapshot handoff,
            Consumer<RuntimeEvent> eventSink
    ) {
        Path workingDirectory = policy.workingDirectory(task);
        String prompt = buildPrompt(task, inputs, handoff);
        List<String> command = command(task, prompt, workingDirectory);

        Process process;
        try {
            process = new ProcessBuilder(command)
                    .directory(workingDirectory.toFile())
                    .redirectErrorStream(false)
                    .start();
        } catch (IOException failure) {
            throw new AgentProcessException(runtime(), "failed to start executable " + command.get(0), failure);
        }

        activeProcesses.put(taskId, process);
        try {
            // CLI prompts are argv inputs. Codex also waits for EOF on piped stdin.
            try {
                process.getOutputStream().close();
            } catch (IOException e) {
                throw new AgentProcessException(runtime(), "could not close CLI stdin", e);
            }
            eventSink.accept(RuntimeEvent.of(runtime(), "process.started", "started " + command.get(0)));
            return awaitProcess(agent, taskId, task, handoff, eventSink, process);
        } finally {
            activeProcesses.remove(taskId, process);
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private Artifact awaitProcess(
            AgentCard agent,
            String taskId,
            TaskNodeSpec task,
            HandoffSnapshot handoff,
            Consumer<RuntimeEvent> eventSink,
            Process process
    ) {

        AtomicReference<String> finalText = new AtomicReference<>("");
        List<String> completedSteps = Collections.synchronizedList(new ArrayList<>());

        CompletableFuture<Void> stdoutReader = CompletableFuture.runAsync(
                () -> readStdout(process, finalText, completedSteps, eventSink), executor
        );
        CompletableFuture<String> stderrReader = CompletableFuture.supplyAsync(
                () -> drainErrors(process), executor
        );

        boolean finished;
        try {
            finished = process.waitFor(policy.timeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new AgentProcessException(runtime(), "agent execution interrupted", failure);
        }
        if (!finished) {
            process.destroyForcibly();
            throw new AgentProcessException(runtime(), "agent execution timed out after " + policy.timeout(), null);
        }
        String stderrTail = stderrReader.join();
        try {
            stdoutReader.join();
        } catch (java.util.concurrent.CompletionException stdoutFailure) {
            Throwable cause = stdoutFailure.getCause() == null ? stdoutFailure : stdoutFailure.getCause();
            if (cause instanceof AgentQuotaExhaustedException quota) {
                throw quota;
            }
            String combined = (cause.getMessage() == null ? "" : cause.getMessage()) + " " + stderrTail;
            if (QuotaSignalClassifier.isQuotaSignal(combined)) {
                throw new AgentQuotaExhaustedException(
                        runtime(),
                        runtime() + " quota exhausted",
                        QuotaSignalClassifier.parseRetryAfter(combined).orElse(null),
                        snapshotSteps(completedSteps),
                        cause
                );
            }
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new AgentProcessException(runtime(), "agent stdout stream failed", cause);
        }
        if (process.exitValue() != 0) {
            if (QuotaSignalClassifier.isQuotaSignal(stderrTail)) {
                throw new AgentQuotaExhaustedException(
                        runtime(),
                        runtime() + " exited with quota exhaustion (" + process.exitValue() + ")",
                        QuotaSignalClassifier.parseRetryAfter(stderrTail).orElse(null),
                        snapshotSteps(completedSteps),
                        null
                );
            }
            throw new AgentProcessException(
                    runtime(),
                    runtime() + " exited with " + process.exitValue() + " (check local CLI login and quota)",
                    null
            );
        }

        if (finalText.get().isBlank()) {
            if (QuotaSignalClassifier.isQuotaSignal(stderrTail)) {
                throw new AgentQuotaExhaustedException(
                        runtime(),
                        runtime() + " quota exhausted without final response",
                        QuotaSignalClassifier.parseRetryAfter(stderrTail).orElse(null),
                        snapshotSteps(completedSteps),
                        null
                );
            }
            throw new AgentProcessException(runtime(), "CLI exited without a final response", null);
        }
        String content = finalText.get().trim();
        content = policy.limit(content);
        eventSink.accept(RuntimeEvent.of(runtime(), "process.completed", "agent process completed"));
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("agentId", agent.id());
        metadata.put("runtime", runtime());
        metadata.put("skill", task.skill());
        if (handoff != null) {
            metadata.put("handoffFrom", handoff.previousAgentId());
            metadata.put("handoffReason", handoff.interruptionReason());
        }
        return new Artifact(
                UUID.randomUUID().toString(), taskId, task.nodeId() + "-artifact", "text/markdown", content,
                Map.copyOf(metadata), Instant.now()
        );
    }

    protected final void appendModel(List<String> args, TaskNodeSpec task) {
        String model = task.metadata().get("model." + runtime());
        if (model == null) return;
        if (!model.matches("[A-Za-z0-9][A-Za-z0-9._/-]{0,95}")) {
            throw new IllegalArgumentException("invalid model identifier");
        }
        args.add("--model");
        args.add(model);
    }

    protected abstract List<String> command(TaskNodeSpec task, String prompt, Path workingDirectory);

    protected void onJsonEvent(
            JsonNode event,
            AtomicReference<String> finalText,
            List<String> completedSteps,
            Consumer<RuntimeEvent> eventSink
    ) {
        onJsonEvent(event, finalText, eventSink);
        String type = event.path("type").asText(event.path("event").asText("event"));
        recordStep(completedSteps, type);
    }

    protected void onJsonEvent(
            JsonNode event,
            AtomicReference<String> finalText,
            Consumer<RuntimeEvent> eventSink
    ) {
        String type = event.path("type").asText("event");
        String message = firstText(event, "message", "text", "response", "result");
        if (!message.isBlank()) {
            finalText.set(message);
        }
        eventSink.accept(new RuntimeEvent(runtime(), type, abbreviate(message, 500), Map.of(), Instant.now()));
    }

    protected final void recordStep(List<String> completedSteps, String step) {
        if (completedSteps == null || step == null || step.isBlank()) {
            return;
        }
        synchronized (completedSteps) {
            if (completedSteps.size() >= MAX_STEP_BREADCRUMBS) {
                completedSteps.remove(0);
            }
            completedSteps.add(step);
        }
    }

    protected final List<String> snapshotSteps(List<String> completedSteps) {
        if (completedSteps == null) {
            return List.of();
        }
        synchronized (completedSteps) {
            return List.copyOf(completedSteps);
        }
    }

    protected final String firstText(JsonNode node, String... fields) {
        for (String field : fields) {
            JsonNode value = node.get(field);
            if (value != null && value.isTextual() && !value.asText().isBlank()) {
                return value.asText();
            }
        }
        return "";
    }

    protected final String abbreviate(String value, int limit) {
        if (value == null) {
            return "";
        }
        String normalized = value.replace('\n', ' ').replace('\r', ' ').trim();
        return normalized.length() <= limit ? normalized : normalized.substring(0, limit) + "...";
    }

    String buildPrompt(TaskNodeSpec task, List<Artifact> inputs, HandoffSnapshot handoff) {
        StringBuilder prompt = new StringBuilder(task.instruction());
        if (!inputs.isEmpty()) {
            String upstream = inputs.stream()
                    .map(artifact -> "--- Artifact: " + artifact.name() + " ---\n" + artifact.content())
                    .collect(Collectors.joining("\n\n"));
            prompt.append("\n\nUse the following upstream artifacts as input:\n\n").append(upstream);
        }
        if (handoff != null) {
            prompt.append("\n\n").append(handoff.toPromptSection());
        }
        return prompt.toString();
    }

    private void readStdout(
            Process process,
            AtomicReference<String> finalText,
            List<String> completedSteps,
            Consumer<RuntimeEvent> eventSink
    ) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)
        )) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode event;
                try {
                    event = objectMapper.readTree(line);
                } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
                    continue; // Ignore CLI banners and warnings, never use them as artifacts.
                }
                if (event.isObject()) onJsonEvent(event, finalText, completedSteps, eventSink);
            }
        } catch (IOException failure) {
            throw new AgentProcessException(runtime(), "failed to read agent stdout", failure);
        }
    }

    private String drainErrors(Process process) {
        // Diagnostic output can contain local paths, credentials or raw provider responses.
        // Retain only a bounded, secret-redacted tail for quota/rate-limit classification; never expose in artifacts.
        StringBuilder tail = new StringBuilder();
        char[] buffer = new char[512];
        try (var reader = new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8)) {
            int read;
            while ((read = reader.read(buffer)) != -1) {
                tail.append(buffer, 0, read);
                if (tail.length() > MAX_STDERR_TAIL_CHARS * 2) {
                    tail.delete(0, tail.length() - MAX_STDERR_TAIL_CHARS);
                }
            }
        } catch (IOException failure) {
            throw new AgentProcessException(runtime(), "failed to drain agent stderr", failure);
        }
        return QuotaSignalClassifier.redact(tail.toString(), MAX_STDERR_TAIL_CHARS);
    }
}
