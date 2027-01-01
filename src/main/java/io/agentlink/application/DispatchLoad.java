package io.agentlink.application;

import io.agentlink.domain.AgentCard;
import io.agentlink.domain.AgentTask;
import io.agentlink.domain.Workflow;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Atomic selection/reservation per coordinator. Subagents on one runtime share pressure. */
final class DispatchLoad {
    private final Map<String, Integer> active = new HashMap<>();

    private String pool(AgentCard agent) {
        return agent.endpoint().startsWith("process://") ? agent.endpoint() : agent.id();
    }

    synchronized int count(AgentCard agent) {
        return active.getOrDefault(pool(agent), 0);
    }

    synchronized Runnable reserve(AgentCard agent) {
        String key = pool(agent);
        active.merge(key, 1, Integer::sum);
        AtomicBoolean released = new AtomicBoolean();
        return () -> {
            if (released.compareAndSet(false, true)) {
                synchronized (this) {
                    active.compute(key, (k, n) -> n == 1 ? null : n - 1);
                }
            }
        };
    }

    synchronized long score(Workflow w, AgentTask t, AgentCard a, boolean local,
                            AdaptiveScheduler.Policy p, LatencyHistory history) {
        long base = AdaptiveScheduler.cost(w, t, a, local, p, history);
        if (p != AdaptiveScheduler.Policy.FACTORY && p != AdaptiveScheduler.Policy.NO_DYNAMIC) return base;
        // Saturate the backlog multiplier to prevent one busy pool from starving indefinitely.
        return base + base * Math.min(4, count(a)) * 3 / 4;
    }
}
