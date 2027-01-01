package io.agentlink.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentlink.domain.*;
import io.agentlink.infrastructure.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Discrete-event replay through the same orchestrator. No model calls or sleeps. */
class MeasuredReplayTest {
    record Row(int index, String task, String agent, String split, long ms, String state, boolean passed) {}
    record Event(long end, String node, String agent, CompletableFuture<Artifact> future) {}
    record Sample(int seed, String policy, long ms, int passed, String route) {}
    static final List<String> AGENTS = List.of("codex-cli", "agy-cli");

    @Test void replayMeasuredPairs() throws Exception {
        var mapper = new ObjectMapper();
        var input = Path.of(System.getProperty("pairs", "docs/runs/paired.json"));
        var rows = mapper.readValue(input.toFile(), Row[].class);
        Map<String, Row> data = new HashMap<>();
        var history = new LatencyHistory();
        for (var row : rows) {
            assertThat(row.state).isEqualTo("COMPLETED");
            assertThat(data.put(row.index + row.agent, row)).isNull();
            assertThat(row.split).isEqualTo(row.index < 4 ? "train" : "test");
            if (row.index < 4) history.record("bench", row.agent, "coding", row.ms);
        }
        assertThat(data).hasSize(24);
        Map<String, String> calibration = new HashMap<>();
        for (String id : AGENTS) {
            long ms = history.predict("bench", id, "coding", -1);
            assertThat(ms).isPositive();
            calibration.put("calibratedMs." + id, Long.toString(ms));
        }
        var samples = new ArrayList<Sample>();
        for (int seed = 0; seed < 100; seed++) {
            for (var policy : java.util.EnumSet.range(AdaptiveScheduler.Policy.FULL, AdaptiveScheduler.Policy.LEGACY)) {
                samples.add(replay(data, calibration, seed, policy, -1));
            }
        }
        mapper.writerWithDefaultPrettyPrinter().writeValue(Path.of("target/replay.json").toFile(), samples);
        // The archived baseline above retains its original calibration. For this separate
        // sensitivity sweep the scheduler learns elapsed times from the virtual clock.
        var sweep = new LinkedHashMap<Integer,List<Sample>>();
        for (int penalty : List.of(0, 50, 100)) {
            var group = new ArrayList<Sample>();
            for (int seed = 0; seed < 100; seed++) {
                for (String name : List.of("FACTORY", "NO_WIP", "NO_DYNAMIC", "FULL", "LEAST_LOAD")) {
                    group.add(replay(data, calibration, seed, AdaptiveScheduler.Policy.valueOf(name), penalty));
                }
            }
            sweep.put(penalty,group);
        }
        mapper.writeValue(Path.of("target/contention.json").toFile(), sweep);
    }

    private Sample replay(Map<String, Row> data, Map<String, String> calibration, int seed,
                          AdaptiveScheduler.Policy policy, int penaltyPct) {
        var rng = new Random(seed);
        var tasks = new ArrayList<>(List.of(4, 5, 6, 7, 8, 9, 10, 11));
        Collections.shuffle(tasks, rng);
        // Three roots and two branches joining at the last node. Node IDs are permuted independently.
        var names = new ArrayList<>(List.of("a", "b", "c", "d", "e", "f", "g", "h"));
        Collections.shuffle(names, rng);
        int[][] edges = {{}, {}, {}, {0}, {3}, {1}, {4, 5}, {2, 6}};
        var nodes = new ArrayList<TaskNodeSpec>();
        for (int i = 0; i < tasks.size(); i++) {
            var meta = new HashMap<>(calibration);
            meta.put("files", "bug.py");
            if (i == 0) meta.put("agentId", AGENTS.get(seed % 2));
            var parents = Arrays.stream(edges[i]).mapToObj(names::get).toList();
            nodes.add(new TaskNodeSpec(names.get(i), "coding", "repair " + tasks.get(i), parents, meta));
        }
        var directory = new InMemoryAgentDirectory();
        for (String id : AGENTS) directory.register(new AgentCard(id, id, "local://" + id, "1",
                List.of(new AgentSkill("coding", "coding")), true, id.equals("codex-cli") ? 20 : 35));
        var events = new PriorityQueue<>(Comparator.comparingLong(Event::end).thenComparing(Event::node));
        long[] clock = {0};
        int[] passed = {0};
        var route = new StringBuilder();
        AgentInvoker invoker = (agent, id, task, inputs, sink) -> {
            int index = tasks.get(names.indexOf(task.nodeId()));
            var row = data.get(index + agent.id());
            if (row.passed) passed[0]++;
            route.append(task.nodeId()).append(agent.id().charAt(0));
            var future = new CompletableFuture<Artifact>();
            // Only the new arrival pays an assumed slowdown when its runtime is already busy.
            boolean busy = events.stream().anyMatch(e -> e.agent.equals(agent.id()));
            long delay = busy && penaltyPct > 0 ? row.ms * penaltyPct / 100 : 0;
            events.add(new Event(clock[0] + row.ms + delay, task.nodeId(), agent.id(), future));
            return future;
        };
        var service = new WorkflowOrchestrator(directory, invoker, new InMemoryWorkflowStore(),
                new InMemoryTaskEventBus(200), new WorkflowValidator(), Runnable::run, new SimpleMeterRegistry(),
                new InMemoryWorkflowLeaseManager(), new AgentLinkTelemetry(OpenTelemetry.noop()),
                mock(TenantControlPlane.class), "node", Duration.ofMinutes(1));
        service.schedulerSlots = 2;
        service.policy = policy;
        if (penaltyPct >= 0) service.schedulerClock = () -> clock[0] * 1_000_000L;
        service.create(new CreateWorkflowCommand("trial", "replay", nodes));
        while (!events.isEmpty()) {
            assertThat(events.size()).isLessThanOrEqualTo(2);
            var e = events.remove();
            clock[0] = e.end;
            e.future.complete(new Artifact(e.node, e.node, "out", "text/plain", "ok", Map.of(), null));
        }
        assertThat(route.length()).isEqualTo(16);
        assertThat(service.get("trial").tasks()).allMatch(t -> t.state() == TaskState.COMPLETED);
        return new Sample(seed, policy.name(), clock[0], passed[0], route.toString());
    }
}
