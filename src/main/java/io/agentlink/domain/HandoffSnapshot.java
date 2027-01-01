package io.agentlink.domain;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Portable "Logical PCB" captured when an execution is interrupted on one runtime core
 * (for example, due to a 5-hour provider quota trap or coordinator restart) and migrated
 * to another compatible runtime core sharing upstream Artifacts and workspace state.
 */
public record HandoffSnapshot(
        String previousAgentId,
        String previousRuntime,
        String interruptionReason,
        List<String> completedSteps,
        String workspaceSummary,
        Instant capturedAt
) {
    public HandoffSnapshot {
        Objects.requireNonNull(previousAgentId, "previousAgentId must not be null");
        Objects.requireNonNull(previousRuntime, "previousRuntime must not be null");
        Objects.requireNonNull(interruptionReason, "interruptionReason must not be null");
        completedSteps = completedSteps == null ? List.of() : List.copyOf(completedSteps);
        workspaceSummary = workspaceSummary == null ? "" : workspaceSummary.trim();
        capturedAt = capturedAt == null ? Instant.now() : capturedAt;
    }

    public String toPromptSection() {
        StringBuilder section = new StringBuilder();
        section.append("--- Handoff Snapshot (Logical PCB) ---\n");
        section.append("Interrupted agent: ").append(previousAgentId)
                .append(" (runtime: ").append(previousRuntime).append(")\n");
        section.append("Interruption reason: ").append(interruptionReason).append("\n");
        if (!completedSteps.isEmpty()) {
            section.append("Completed runtime steps before interruption:\n");
            completedSteps.forEach(step -> section.append("- ").append(step).append("\n"));
        }
        if (!workspaceSummary.isBlank()) {
            section.append("Shared workspace checkpoint:\n").append(workspaceSummary).append("\n");
        }
        section.append("Continuation contract: Inspect the shared workspace state and completed steps above first. ")
                .append("Preserve valid existing changes on disk, complete only the remaining work, ")
                .append("and produce the required final output.");
        return section.toString();
    }
}
