package io.agentlink.application;

import io.agentlink.domain.AgentCard;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.time.Duration;

public interface AgentDirectory {
    void register(AgentCard card);
    Optional<AgentCard> select(String skill);
    Optional<AgentCard> findById(String agentId);
    List<AgentCard> list();

    default void register(String tenantId, AgentCard card) {
        register(card);
    }

    default Optional<AgentCard> select(String tenantId, String skill) {
        return select(skill);
    }

    default Optional<AgentCard> selectExcluding(String tenantId, String skill, Set<String> excludedAgentIds) {
        Set<String> excluded = excludedAgentIds == null ? Set.of() : excludedAgentIds;
        return list(tenantId).stream()
                .filter(agent -> !excluded.contains(agent.id()))
                .filter(agent -> !isCoolingDown(tenantId, agent.id()))
                .filter(agent -> agent.supports(skill))
                .min(Comparator.comparingInt(AgentCard::load).thenComparing(AgentCard::id));
    }

    default Optional<AgentCard> findById(String tenantId, String agentId) {
        return findById(agentId);
    }

    default List<AgentCard> list(String tenantId) {
        return list();
    }

    default boolean heartbeat(String agentId, boolean healthy, int load, Duration ttl) {
        return false;
    }

    default boolean unregister(String agentId) {
        return false;
    }

    default boolean heartbeat(String tenantId, String agentId, boolean healthy, int load, Duration ttl) {
        return heartbeat(agentId, healthy, load, ttl);
    }

    default boolean unregister(String tenantId, String agentId) {
        return unregister(agentId);
    }

    default boolean cooldown(String agentId, Duration duration, String reason) {
        return cooldown("_system", agentId, duration, reason);
    }

    default boolean cooldown(String tenantId, String agentId, Duration duration, String reason) {
        return false;
    }

    default boolean isCoolingDown(String tenantId, String agentId) {
        return false;
    }
}
