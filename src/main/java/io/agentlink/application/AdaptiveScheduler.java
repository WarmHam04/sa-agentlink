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
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.Arrays;
import java.util.PriorityQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/** Per-workflow, non-preemptive list scheduling. Costs are estimates in milliseconds. */
final class AdaptiveScheduler {
    enum Policy { FULL, LEAST_LOAD, NO_HISTORY, NO_AFFINITY, NO_RANK, LEGACY, FACTORY, NO_WIP, NO_DYNAMIC }

    private record Job(AgentTask task, Supplier<CompletableFuture<Artifact>> action,
                       CompletableFuture<Artifact> result) {}

    private final Map<String, Long> ranks = new HashMap<>();
    private final PriorityQueue<Job> ready;
    private final Executor executor;
    private int free;
    private boolean started;

    AdaptiveScheduler(Workflow workflow, int slots, Executor executor, Policy policy) {
        this.executor = executor;
        this.free = slots;
        Map<String, List<AgentTask>> children = new HashMap<>();
        workflow.tasks().forEach(t -> t.spec().dependsOn().forEach(parent ->
                children.computeIfAbsent(parent, ignored -> new ArrayList<>()).add(t)));
        if (policy != Policy.NO_RANK && policy != Policy.LEAST_LOAD) {
            workflow.tasks().forEach(t -> rank(t, children));
        }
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
        return ranks.getOrDefault(task.spec().nodeId(), 0L);
    }

    static long estimate(AgentTask task, String key, long fallback) {
        try {
            long value = Long.parseLong(task.spec().metadata().getOrDefault(key, ""));
            return value > 0 && value <= 3600000 ? value : fallback;
        } catch (NumberFormatException invalid) {
            return fallback;
        }
    }

    private static Set<String> tokens(String text, String separator) {
        var values = new HashSet<>(Arrays.asList(text.split(separator)));
        values.removeIf(String::isBlank);
        return values;
    }

    private static int overlap(Set<String> x, Set<String> y) {
        long common = x.stream().filter(y::contains).count();
        return (int) (100 * common / Math.max(1, x.size() + y.size() - common));
    }

    // Only declared ancestors participate. Concurrent unrelated branches cannot change the score.
    static int affinity(Workflow workflow, AgentTask task, AgentCard agent, Policy policy) {
        if (policy == Policy.NO_AFFINITY || policy == Policy.LEAST_LOAD) return 0;
        var parents = task.spec().dependsOn();
        if (parents.isEmpty()) return 0;
        String workspace = task.spec().metadata().getOrDefault("workingDirectory", ".");
        var files = tokens(task.spec().metadata().getOrDefault("files", ""), "\\s*,\\s*");
        var words = tokens(task.spec().instruction().toLowerCase(Locale.ROOT), "[^\\p{L}\\p{N}_]+");
        int hits = 0, similarity = 0;
        var pending = new java.util.ArrayDeque<>(parents);
        var visited = new HashSet<String>();
        while (!pending.isEmpty()) {
            var id = pending.remove();
            if (!visited.add(id)) continue;
            var ancestor = workflow.task(id);
            var spec = ancestor.spec();
            if (policy != Policy.LEGACY) pending.addAll(spec.dependsOn());
            if (!agent.id().equals(ancestor.agentId()) ||
                    !workspace.equals(spec.metadata().getOrDefault("workingDirectory", "."))) continue;
            if (parents.contains(id)) hits++;
            if (!files.isEmpty() && policy != Policy.LEGACY) {
                int fileScore = overlap(files, tokens(spec.metadata().getOrDefault("files", ""), "\\s*,\\s*"));
                int textScore = overlap(words, tokens(spec.instruction().toLowerCase(Locale.ROOT), "[^\\p{L}\\p{N}_]+"));
                similarity = Math.max(similarity, (2 * fileScore + textScore) / 3);
            }
        }
        int direct = 100 * hits / parents.size();
        return files.isEmpty() || policy == Policy.LEGACY ? direct : (direct + similarity) / 2;
    }

    static String profile(AgentTask task, AgentCard agent) {
        String runtime = agent.endpoint().replace("process://", "");
        return task.spec().skill() + "/" + task.spec().metadata().getOrDefault("model." + runtime, "default");
    }

    static long cost(Workflow workflow, AgentTask task, AgentCard agent, boolean local,
                     Policy policy, LatencyHistory history) {
        if (policy == Policy.LEAST_LOAD) return agent.load();
        long fallback = estimate(task, "estimateMs", 10000);
        boolean learn = policy != Policy.NO_HISTORY && policy != Policy.LEGACY;
        long duration = learn ? history.predict(workflow.tenantId(), agent.id(), task.spec().skill(), fallback) : fallback;
        if (learn) duration = estimate(task, "calibratedMs." + agent.id(), duration);
        if (policy == Policy.FACTORY || policy == Policy.NO_WIP || policy == Policy.NO_DYNAMIC) {
            duration = estimate(task, "calibratedMs." + agent.id(), fallback);
            if (policy != Policy.NO_DYNAMIC) {
                duration = history.adaptive(workflow.tenantId(), agent.id(), profile(task, agent), duration);
            }
        }
        duration = estimate(task, "estimateMs." + agent.id(), duration);
        long queue = duration * agent.load() / 100;
        long restore = local ? 0 : estimate(task, "restoreMs", 5000)
                * (100 - affinity(workflow, task, agent, policy)) / 100;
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
