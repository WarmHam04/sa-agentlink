package io.agentlink.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentlink.domain.RuntimeEvent;
import io.agentlink.domain.TaskNodeSpec;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

@Component
public class CodexCliRuntimeAdapter extends AbstractCliRuntimeAdapter {
    public CodexCliRuntimeAdapter(
            ObjectMapper objectMapper,
            CliExecutionPolicy policy,
            @Qualifier("agentProcessExecutor") Executor executor
    ) {
        super(objectMapper, policy, executor);
    }

    @Override
    public String runtime() {
        return "codex";
    }

    @Override
    protected List<String> command(TaskNodeSpec task, String prompt, Path workingDirectory) {
        String sandbox = task.metadata().getOrDefault("sandbox", "read-only");
        if (!List.of("read-only", "workspace-write").contains(sandbox)) {
            throw new IllegalArgumentException("Codex sandbox must be read-only or workspace-write");
        }
        List<String> command = new ArrayList<>(List.of(
                "codex", "exec", "--json", "--ephemeral", "--sandbox", sandbox,
                "--skip-git-repo-check", "-C", workingDirectory.toString()
        ));
        appendModel(command, task);
        command.add("--");
        command.add(prompt);
        return command;
    }

    @Override
    protected void onJsonEvent(
            JsonNode event,
            AtomicReference<String> finalText,
            Consumer<RuntimeEvent> eventSink
    ) {
        onJsonEvent(event, finalText, new ArrayList<>(), eventSink);
    }

    @Override
    protected void onJsonEvent(
            JsonNode event,
            AtomicReference<String> finalText,
            List<String> completedSteps,
            Consumer<RuntimeEvent> eventSink
    ) {
        String type = event.path("type").asText("event");
        if (type.equals("item.completed")) {
            String itemType = event.path("item").path("type").asText("item");
            recordStep(completedSteps, "item.completed(" + itemType + ")");
            if (itemType.equals("agent_message")) {
                String message = event.path("item").path("text").asText("");
                if (!message.isBlank()) {
                    finalText.set(message);
                }
            }
        } else if (type.equals("turn.failed") || type.equals("error")) {
            String diagnostic = extractErrorText(event);
            if (QuotaSignalClassifier.isQuotaSignal(diagnostic)) {
                throw new AgentQuotaExhaustedException(
                        runtime(),
                        "Codex quota exhausted",
                        QuotaSignalClassifier.parseRetryAfter(diagnostic).orElse(null),
                        snapshotSteps(completedSteps),
                        null
                );
            }
            if (type.equals("turn.failed")) {
                throw new AgentProcessException(runtime(), "Codex reported a failed turn", null);
            }
        } else {
            recordStep(completedSteps, type);
        }
        eventSink.accept(new RuntimeEvent(runtime(), type, "", Map.of(), Instant.now()));
    }

    private String extractErrorText(JsonNode event) {
        StringBuilder text = new StringBuilder();
        appendIfText(text, event.get("message"));
        appendIfText(text, event.path("error").get("message"));
        appendIfText(text, event.path("error").get("code"));
        appendIfText(text, event.path("error").get("type"));
        return text.toString();
    }

    private void appendIfText(StringBuilder builder, JsonNode node) {
        if (node != null && node.isTextual() && !node.asText().isBlank()) {
            if (!builder.isEmpty()) {
                builder.append(' ');
            }
            builder.append(node.asText());
        }
    }
}
