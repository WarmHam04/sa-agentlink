package io.agentlink.infrastructure;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Raised when an underlying runtime core hits a provider usage window, quota ceiling,
 * or rate-limit trap (e.g., Codex 5-hour quota exhaustion or HTTP 429).
 * Signals the orchestrator to cool down this core and migrate the Task with a HandoffSnapshot.
 */
public class AgentQuotaExhaustedException extends AgentProcessException {
    private final Duration retryAfter;
    private final List<String> completedSteps;

    public AgentQuotaExhaustedException(
            String runtime,
            String message,
            Duration retryAfter,
            List<String> completedSteps,
            Throwable cause
    ) {
        super(runtime, message, cause);
        this.retryAfter = retryAfter;
        this.completedSteps = completedSteps == null ? List.of() : List.copyOf(completedSteps);
    }

    public Optional<Duration> retryAfter() {
        return Optional.ofNullable(retryAfter);
    }

    public List<String> completedSteps() {
        return completedSteps;
    }
}
