package io.agentlink.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentlink.domain.TaskNodeSpec;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import io.agentlink.domain.RuntimeEvent;

@Component
public class AgyCliRuntimeAdapter extends AbstractCliRuntimeAdapter {
    public AgyCliRuntimeAdapter(
            ObjectMapper objectMapper,
            CliExecutionPolicy policy,
            @Qualifier("agentProcessExecutor") Executor executor
    ) {
        super(objectMapper, policy, executor);
    }

    @Override
    public String runtime() {
        return "agy";
    }

    @Override
    protected List<String> command(TaskNodeSpec task, String prompt, Path workingDirectory) {
        String mode = task.metadata().getOrDefault("mode", "plan");
        if (!List.of("plan", "accept-edits", "auto").contains(mode)) {
            throw new IllegalArgumentException("agy mode must be plan, accept-edits or auto");
        }
        var args = new java.util.ArrayList<>(List.of("agy", "--print", prompt, "--mode", mode,
                "--add-dir", workingDirectory.toString(),
                "--print-timeout", "10m", "--output-format", "stream-json"));
        appendModel(args, task);
        return args;
    }

    @Override
    protected void onJsonEvent(JsonNode event, AtomicReference<String> finalText,
                               Consumer<RuntimeEvent> eventSink) {
        onJsonEvent(event, finalText, new java.util.ArrayList<>(), eventSink);
    }

    @Override
    protected void onJsonEvent(
            JsonNode event,
            AtomicReference<String> finalText,
            List<String> completedSteps,
            Consumer<RuntimeEvent> eventSink
    ) {
        String type = event.path("event").asText("event");
        if ("result".equals(type)) {
            JsonNode result = event.path("result");
            if (!"SUCCESS".equals(result.path("status").asText())) {
                String diagnostic = result.path("error").asText("") + " " + result.path("response").asText("");
                if (QuotaSignalClassifier.isQuotaSignal(diagnostic)) {
                    throw new AgentQuotaExhaustedException(
                            runtime(),
                            "Antigravity quota exhausted",
                            QuotaSignalClassifier.parseRetryAfter(diagnostic).orElse(null),
                            snapshotSteps(completedSteps),
                            null
                    );
                }
                throw new AgentProcessException(runtime(), "Antigravity reported a failed turn", null);
            }
            finalText.set(result.path("response").asText(""));
        } else {
            recordStep(completedSteps, type);
        }
        // Step updates may contain private tool arguments or partial responses.
        eventSink.accept(RuntimeEvent.of(runtime(), type, ""));
    }
}
