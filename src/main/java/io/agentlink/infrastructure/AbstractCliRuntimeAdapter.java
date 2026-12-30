package io.agentlink.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentlink.application.AgentRuntimeAdapter;
import io.agentlink.domain.AgentCard;
import io.agentlink.domain.Artifact;
import io.agentlink.domain.RuntimeEvent;
import io.agentlink.domain.TaskNodeSpec;
import org.springframework.beans.factory.annotation.Qualifier;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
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
        return CompletableFuture.supplyAsync(() -> executeProcess(agent, taskId, task, inputs, eventSink), executor);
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
            Consumer<RuntimeEvent> eventSink
    ) {
        Path workingDirectory = policy.workingDirectory(task);
        String prompt = buildPrompt(task, inputs);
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
            return awaitProcess(agent, taskId, task, eventSink, process);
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
            Consumer<RuntimeEvent> eventSink,
            Process process
    ) {

        AtomicReference<String> finalText = new AtomicReference<>("");

        CompletableFuture<Void> stdoutReader = CompletableFuture.runAsync(
                () -> readStdout(process, finalText, eventSink), executor
        );
        CompletableFuture<Void> stderrReader = CompletableFuture.runAsync(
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
        stdoutReader.join();
        stderrReader.join();
        if (process.exitValue() != 0) {
            throw new AgentProcessException(
                    runtime(),
                    runtime() + " exited with " + process.exitValue() + " (check local CLI login and quota)",
                    null
            );
        }

        if (finalText.get().isBlank()) {
            throw new AgentProcessException(runtime(), "CLI exited without a final response", null);
        }
        String content = finalText.get().trim();
        content = policy.limit(content);
        eventSink.accept(RuntimeEvent.of(runtime(), "process.completed", "agent process completed"));
        return new Artifact(
                UUID.randomUUID().toString(), taskId, task.nodeId() + "-artifact", "text/markdown", content,
                Map.of("agentId", agent.id(), "runtime", runtime(), "skill", task.skill()), Instant.now()
        );
    }

    protected abstract List<String> command(TaskNodeSpec task, String prompt, Path workingDirectory);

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

    private String buildPrompt(TaskNodeSpec task, List<Artifact> inputs) {
        if (inputs.isEmpty()) {
            return task.instruction();
        }
        String upstream = inputs.stream()
                .map(artifact -> "--- Artifact: " + artifact.name() + " ---\n" + artifact.content())
                .collect(Collectors.joining("\n\n"));
        return task.instruction() + "\n\nUse the following upstream artifacts as input:\n\n" + upstream;
    }

    private void readStdout(
            Process process,
            AtomicReference<String> finalText,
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
                if (event.isObject()) onJsonEvent(event, finalText, eventSink);
            }
        } catch (IOException failure) {
            throw new AgentProcessException(runtime(), "failed to read agent stdout", failure);
        }
    }

    private void drainErrors(Process process) {
        // Diagnostic output can contain local paths, credentials or raw provider responses.
        try (var errors = process.getErrorStream()) {
            errors.transferTo(java.io.OutputStream.nullOutputStream());
        } catch (IOException failure) {
            throw new AgentProcessException(runtime(), "failed to drain agent stderr", failure);
        }
    }
}
