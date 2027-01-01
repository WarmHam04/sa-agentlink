package io.agentlink.domain;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

public final class AgentTask {
    private final String id;
    private final String contextId;
    private final TaskNodeSpec spec;
    private final Instant createdAt;
    private final AtomicReference<TaskState> state;
    private volatile String agentId;
    private volatile Artifact artifact;
    private volatile String error;
    private volatile Instant updatedAt;

    public AgentTask(String contextId, TaskNodeSpec spec) {
        this(UUID.randomUUID().toString(), contextId, spec, TaskState.SUBMITTED, null, null, null, Instant.now(), Instant.now());
    }

    private AgentTask(
            String id,
            String contextId,
            TaskNodeSpec spec,
            TaskState state,
            String agentId,
            Artifact artifact,
            String error,
            Instant createdAt,
            Instant updatedAt
    ) {
        this.id = id;
        this.contextId = contextId;
        this.spec = spec;
        this.state = new AtomicReference<>(state);
        this.agentId = agentId;
        this.artifact = artifact;
        this.error = error;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
    }

    public static AgentTask restore(
            String id,
            String contextId,
            TaskNodeSpec spec,
            TaskState state,
            String agentId,
            Artifact artifact,
            String error,
            Instant createdAt,
            Instant updatedAt
    ) {
        return new AgentTask(id, contextId, spec, state, agentId, artifact, error, createdAt, updatedAt);
    }

    public synchronized void assign(String selectedAgentId) {
        if (state.get().terminal()) {
            throw new IllegalStateException("terminal task cannot be assigned");
        }
        this.agentId = selectedAgentId;
        this.updatedAt = Instant.now();
    }

    public synchronized void transition(TaskState target, String failure) {
        TaskState current = state.get();
        if (!allowed(current, target)) {
            throw new IllegalStateException("invalid task transition: " + current + " -> " + target);
        }
        error = failure;
        updatedAt = Instant.now();
        state.set(target);
    }

    public synchronized void complete(Artifact result) {
        if (!allowed(state.get(), TaskState.COMPLETED)) {
            throw new IllegalStateException("cannot complete task in state " + state.get());
        }
        this.artifact = java.util.Objects.requireNonNull(result);
        transition(TaskState.COMPLETED, null);
    }

    /**
     * Resets an in-flight non-terminal task back to SUBMITTED for coordinator checkpoint recovery.
     * Terminal tasks are never modified.
     */
    public synchronized String prepareForCheckpointResume() {
        TaskState current = state.get();
        if (current == TaskState.WORKING || current == TaskState.INPUT_REQUIRED) {
            String previousAgent = this.agentId;
            this.error = null;
            this.updatedAt = Instant.now();
            this.state.set(TaskState.SUBMITTED);
            return previousAgent;
        }
        return null;
    }

    private boolean allowed(TaskState current, TaskState target) {
        if (current.terminal()) {
            return false;
        }
        return switch (current) {
            case SUBMITTED -> Set.of(TaskState.WORKING, TaskState.FAILED, TaskState.CANCELED, TaskState.REJECTED).contains(target);
            case WORKING -> Set.of(TaskState.INPUT_REQUIRED, TaskState.COMPLETED, TaskState.FAILED, TaskState.CANCELED).contains(target);
            case INPUT_REQUIRED -> Set.of(TaskState.WORKING, TaskState.FAILED, TaskState.CANCELED).contains(target);
            default -> false;
        };
    }

    public String id() { return id; }
    public String contextId() { return contextId; }
    public TaskNodeSpec spec() { return spec; }
    public TaskState state() { return state.get(); }
    public String agentId() { return agentId; }
    public Artifact artifact() { return artifact; }
    public String error() { return error; }
    public Instant createdAt() { return createdAt; }
    public Instant updatedAt() { return updatedAt; }
}
