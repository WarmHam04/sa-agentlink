package io.agentlink.infrastructure;

import io.agentlink.domain.AgentCard;
import io.agentlink.domain.AgentSkill;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

class DirectoryRoutingTest {
    private final InMemoryAgentDirectory directory =
            new InMemoryAgentDirectory(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));

    private AgentCard card(String id, String skill, int load) {
        return new AgentCard(id, id, "local://" + id, "1", List.of(
                new AgentSkill(skill, "test")), true, load);
    }

    @Test
    void followsHeartbeatLoadHealthAndExpiryWithoutChangingTheGraph() {
        directory.register(card("a", "review", 15));
        directory.register(card("b", "review", 5));
        directory.register(card("c", "other", 1));
        assertThat(directory.select("review").orElseThrow().id()).isEqualTo("b");
        directory.heartbeat("b", true, 90, Duration.ofSeconds(10));
        assertThat(directory.select("review").orElseThrow().id()).isEqualTo("a");
        directory.heartbeat("a", false, 0, Duration.ofSeconds(10));
        assertThat(directory.select("review").orElseThrow().id()).isEqualTo("b");
        directory.heartbeat("b", true, 1, Duration.ZERO);
        assertThat(directory.select("review")).isEmpty();
        assertThat(directory.findById("b")).isEmpty();
    }

    @Test
    void rejectsOtherTenantsUpdates() {
        var a = card("a", "coding", 5);
        directory.register("team", a);
        assertThat(directory.select("other", "coding")).isEmpty();
        assertThat(directory.heartbeat("other", "a", false, 100, Duration.ZERO)).isFalse();
        assertThatThrownBy(() -> directory.register("other", a)).isInstanceOf(IllegalArgumentException.class);
        assertThat(directory.select("team", "coding")).contains(a);
    }
}
