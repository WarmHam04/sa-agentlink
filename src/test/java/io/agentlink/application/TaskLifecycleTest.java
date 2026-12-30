package io.agentlink.application;

import io.agentlink.domain.*;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

class TaskLifecycleTest {
    @Test
    void lateCompletionsCannotAttachArtifactsOrOverwriteTerminalResults() {
        for (TaskState state : TaskState.values()) {
            if (!state.terminal()) continue;
            AgentTask task = new AgentTask("ctx", new TaskNodeSpec("one", "read", "read", List.of()));
            if (state != TaskState.REJECTED) task.transition(TaskState.WORKING, null);
            task.transition(state, null);
            var late = new Artifact("late", task.id(), "x", "text/plain", "late", Map.of(), Instant.now());
            assertThatThrownBy(() -> task.complete(late)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> task.transition(TaskState.WORKING, null))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(task.artifact()).isNull();
            assertThat(task.state()).isEqualTo(state);
        }
    }
}
