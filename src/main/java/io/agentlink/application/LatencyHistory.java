package io.agentlink.application;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;

/** Process-local rolling median. Keep tenants, skills and runtimes separate. */
final class LatencyHistory {
    private record Key(String tenant, String agent, String skill) {}
    private final Map<Key, ArrayDeque<Long>> samples = new LinkedHashMap<>(128, .75f, true);

    synchronized void record(String tenant, String agent, String skill, long elapsedMs) {
        var bucket = samples.computeIfAbsent(new Key(tenant, agent, skill), key -> new ArrayDeque<>());
        if (samples.size() > 1024) samples.remove(samples.keySet().iterator().next());
        if (bucket.size() == 21) bucket.removeFirst();
        bucket.addLast(Math.min(3600000, Math.max(1, elapsedMs)));
    }

    /** Bounded exponentially weighted updates with a prior, oldest observation first. */
    synchronized long adaptive(String tenant, String agent, String profile, long prior) {
        var bucket = samples.get(new Key(tenant, agent, profile));
        if (bucket == null) return prior;
        double estimate = prior;
        for (long observation : bucket) {
            double clipped = Math.max(estimate / 3, Math.min(estimate * 3, observation));
            estimate += 0.35 * (clipped - estimate);
        }
        return Math.max(1, Math.round(estimate));
    }

    synchronized long predict(String tenant, String agent, String skill, long fallback) {
        var bucket = samples.get(new Key(tenant, agent, skill));
        if (bucket == null || bucket.size() < 3) return fallback;
        var sorted = bucket.stream().sorted().toList();
        return (sorted.get((sorted.size() - 1) / 2) + sorted.get(sorted.size() / 2)) / 2;
    }
}
