package io.agentlink.infrastructure;

import io.agentlink.application.AgentDirectory;
import io.agentlink.domain.AgentCard;
import org.springframework.stereotype.Component;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.time.Clock;
import java.time.Instant;
import java.time.Duration;

@Component
@ConditionalOnProperty(name = "agentlink.persistence.mode", havingValue = "memory", matchIfMissing = true)
public class InMemoryAgentDirectory implements AgentDirectory {
    private final ConcurrentHashMap<String, Registration> agents = new ConcurrentHashMap<>();

    private final Clock clock;

    public InMemoryAgentDirectory() {
        this(Clock.systemUTC());
    }

    InMemoryAgentDirectory(Clock clock) {
        this.clock = clock;
    }

    @Override
    public void register(AgentCard card) {
        register("_system", card);
    }

    @Override
    public void register(String tenantId, AgentCard card) {
        agents.compute(card.id(), (id, previous) -> {
            if (previous != null && !previous.tenantId().equals(tenantId)) {
                throw new IllegalArgumentException("agent ID already registered");
            }
            return new Registration(tenantId, card, Instant.MAX, Instant.MIN, null);
        });
    }

    @Override
    public Optional<AgentCard> select(String skill) {
        return select("_default", skill);
    }

    @Override
    public Optional<AgentCard> select(String tenantId, String skill) {
        return selectExcluding(tenantId, skill, Set.of());
    }

    @Override
    public Optional<AgentCard> selectExcluding(String tenantId, String skill, Set<String> excludedAgentIds) {
        Set<String> excluded = excludedAgentIds == null ? Set.of() : excludedAgentIds;
        return agents.values().stream()
                .filter(registration -> visible(tenantId, registration))
                .filter(registration -> !coolingDown(registration))
                .map(Registration::card)
                .filter(agent -> !excluded.contains(agent.id()))
                .filter(agent -> agent.supports(skill))
                .min(Comparator.comparingInt(AgentCard::load).thenComparing(AgentCard::id));
    }

    @Override
    public Optional<AgentCard> findById(String agentId) {
        return findById("_default", agentId);
    }

    @Override
    public Optional<AgentCard> findById(String tenantId, String agentId) {
        return Optional.ofNullable(agents.get(agentId))
                .filter(registration -> visible(tenantId, registration))
                .filter(registration -> !coolingDown(registration))
                .map(Registration::card);
    }

    @Override
    public List<AgentCard> list() {
        return list("_default");
    }

    @Override
    public List<AgentCard> list(String tenantId) {
        return agents.values().stream()
                .filter(registration -> visible(tenantId, registration))
                .map(Registration::card)
                .sorted(Comparator.comparing(AgentCard::id)).toList();
    }

    @Override
    public boolean heartbeat(String agentId, boolean healthy, int load, Duration ttl) {
        return heartbeat("_system", agentId, healthy, load, ttl);
    }

    @Override
    public boolean heartbeat(String tenantId, String agentId, boolean healthy, int load, Duration ttl) {
        Registration updated = agents.computeIfPresent(agentId, (ignored, registration) ->
                registration.tenantId().equals(tenantId) ? new Registration(tenantId, new AgentCard(
                        registration.card().id(), registration.card().name(), registration.card().endpoint(),
                        registration.card().protocolVersion(), registration.card().skills(), healthy, load,
                        registration.card().streaming()
                ), clock.instant().plus(ttl), registration.cooldownUntil(), registration.cooldownReason()) : registration);
        return updated != null && updated.tenantId().equals(tenantId);
    }

    @Override
    public boolean cooldown(String tenantId, String agentId, Duration duration, String reason) {
        if (duration == null || duration.isNegative() || duration.isZero()) {
            return false;
        }
        Instant cooldownUntil = clock.instant().plus(duration);
        Registration updated = agents.computeIfPresent(agentId, (ignored, registration) ->
                visible(tenantId, registration) ? new Registration(
                        registration.tenantId(), registration.card(), registration.until(),
                        cooldownUntil, reason
                ) : registration);
        return updated != null && updated.cooldownUntil().equals(cooldownUntil);
    }

    @Override
    public boolean isCoolingDown(String tenantId, String agentId) {
        Registration registration = agents.get(agentId);
        return registration != null && visible(tenantId, registration) && coolingDown(registration);
    }

    @Override
    public boolean unregister(String agentId) {
        return unregister("_system", agentId);
    }

    @Override
    public boolean unregister(String tenantId, String agentId) {
        Registration existing = agents.get(agentId);
        return existing != null && existing.tenantId().equals(tenantId) && agents.remove(agentId, existing);
    }

    private boolean visible(String tenantId, Registration registration) {
        return registration.until().isAfter(clock.instant()) &&
                (registration.tenantId().equals("_system") || registration.tenantId().equals(tenantId));
    }

    private boolean coolingDown(Registration registration) {
        return registration.cooldownUntil() != null && registration.cooldownUntil().isAfter(clock.instant());
    }

    private record Registration(
            String tenantId,
            AgentCard card,
            Instant until,
            Instant cooldownUntil,
            String cooldownReason
    ) {
    }
}
