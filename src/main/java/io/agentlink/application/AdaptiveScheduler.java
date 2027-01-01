package io.agentlink.application;

import io.agentlink.domain.AgentCard;
import io.agentlink.domain.AgentTask;
import io.agentlink.domain.Artifact;
import io.agentlink.domain.Workflow;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/** Per-workflow, non-preemptive list scheduling. Costs are estimates in milliseconds. */
final class AdaptiveScheduler {
    private record Job(AgentTask task, Supplier<CompletableFuture<Artifact>> action,
                       CompletableFuture<Artifact> result) {}

    private final Map<String, Long> ranks = new HashMap<>();
    private final PriorityQueue<Job> ready;
    private final Executor executor;
    private int free;
    private boolean started;

    AdaptiveScheduler(Workflow workflow, int slots, Executor executor) {
        this.executor = executor;
        this.free = slots;
        Map<String, List<AgentTask>> children = new HashMap<>();
        workflow.tasks().forEach(t -> t.spec().dependsOn().forEach(parent ->
                children.computeIfAbsent(parent, ignored -> new ArrayList<>()).add(t)));
        workflow.tasks().forEach(t -> rank(t, children));
        ready = new PriorityQueue<>(Comparator.<Job>comparingLong(j -> priority(j.task())).reversed()
                .thenComparing(j -> j.task().spec().nodeId()));
    }

    private long rank(AgentTask task, Map<String, List<AgentTask>> children) {
        String id = task.spec().nodeId();
        if (ranks.containsKey(id)) return ranks.get(id);
        long tail = children.getOrDefault(id, List.of()).stream()
                .mapToLong(child -> rank(child, children)).max().orElse(0);
        long value = task.state().terminal() ? 0 : estimate(task, "estimateMs", 10000) + tail;
        ranks.put(id, value);
        return value;
    }

    long priority(AgentTask task) {
        return ranks.get(task.spec().nodeId());
    }

    static long estimate(AgentTask task, String key, long fallback) {
        try {
            long value = Long.parseLong(task.spec().metadata().getOrDefault(key, ""));
            return value > 0 && value <= 3600000 ? value : fallback;
        } catch (NumberFormatException invalid) {
            return fallback;
        }
    }

    // Direct predecessors in this workspace are a proxy, not evidence of a retained model session.
    static int affinity(Workflow workflow, AgentTask task, AgentCard agent) {
        var parents = task.spec().dependsOn();
        if (parents.isEmpty()) return 0;
        String workspace = task.spec().metadata().getOrDefault("workingDirectory", "");
        long hits = parents.stream().map(workflow::task)
                .filter(p -> agent.id().equals(p.agentId()))
                .filter(p -> workspace.equals(p.spec().metadata().getOrDefault("workingDirectory", "")))
                .count();
        return (int) (100 * hits / parents.size());
    }

    static long cost(Workflow workflow, AgentTask task, AgentCard agent, boolean local) {
        long duration = estimate(task, "estimateMs." + agent.id(), estimate(task, "estimateMs", 10000));
        long queue = duration * agent.load() / 100;
        long restore = local ? 0 : estimate(task, "restoreMs", 5000)
                * (100 - affinity(workflow, task, agent)) / 100;
        long risk = estimate(task, "reworkMs." + agent.id(), 0);
        return duration + queue + restore + risk;
    }

    static boolean waitPreferred(long resetMs, long own, long other) {
        return resetMs > 0 && resetMs <= 30000 && resetMs + own <= other + 250;
    }

    CompletableFuture<Artifact> submit(AgentTask task, Supplier<CompletableFuture<Artifact>> action) {
        var result = new CompletableFuture<Artifact>();
        synchronized (this) {
            ready.add(new Job(task, action, result));
        }
        drain();
        return result;
    }

    void start() {
        synchronized (this) { started = true; }
        drain();
    }

    private void drain() {
        while (true) {
            Job job;
            synchronized (this) {
                if (!started || free == 0 || ready.isEmpty()) return;
                job = ready.remove();
                if (job.task().state().terminal()) {
                    job.result().cancel(false);
                    continue;
                }
                free--;
            }
            try {
                CompletableFuture.supplyAsync(job.action(), executor).thenCompose(f -> f)
                        .whenComplete((value, failure) -> finish(job, value, failure));
            } catch (RuntimeException rejected) {
                finish(job, null, rejected);
            }
        }
    }

    private void finish(Job job, Artifact value, Throwable failure) {
        // Let newly unblocked children compete before releasing this slot.
        if (failure == null) job.result().complete(value);
        else job.result().completeExceptionally(failure);
        synchronized (this) { free++; }
        drain();
    }
}
