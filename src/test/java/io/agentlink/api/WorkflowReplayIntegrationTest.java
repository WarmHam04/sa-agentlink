package io.agentlink.api;

import io.agentlink.application.CreateWorkflowCommand;
import io.agentlink.application.TaskEventBus;
import io.agentlink.domain.TaskEvent;
import io.agentlink.domain.TaskState;
import java.time.Instant;
import io.agentlink.application.WorkflowOrchestrator;
import io.agentlink.domain.TaskNodeSpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import java.util.List;
import java.util.regex.Pattern;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

@SpringBootTest
@AutoConfigureMockMvc
class WorkflowReplayIntegrationTest {
    @Autowired TaskEventBus bus;
    @Autowired MockMvc mvc;
    @Autowired WorkflowOrchestrator orchestrator;

    @Test
    void reconnectSkipsConsumedEventsWithHeaderOrQuery() throws Exception {
        var workflow = orchestrator.create(new CreateWorkflowCommand("replay-case", "analysis",
                List.of(new TaskNodeSpec("one", "analysis", "check one", List.of()))));
        for (int i = 0; i < 150; i++) {
            if (orchestrator.get(workflow.contextId()).tasks().get(0).state().terminal()) break;
            Thread.sleep(20);
        }
        assertThat(orchestrator.get(workflow.contextId()).tasks().get(0).state()).isEqualTo(TaskState.COMPLETED);
        List<Long> ids = List.of();
        for (int i = 0; i < 100; i++) {
            ids = replay(0, 0);
            if (ids.size() >= 3) break;
            Thread.sleep(20);
        }
        assertThat(ids).hasSizeGreaterThanOrEqualTo(3).isSorted().doesNotHaveDuplicates();
        assertThat(replay(ids.get(0), 0)).containsExactlyElementsOf(ids.subList(1, ids.size()));
        assertThat(replay(ids.get(0), ids.get(1))).containsExactlyElementsOf(ids.subList(2, ids.size()));
        long last = ids.get(ids.size()-1);
        var stream = mvc.perform(get("/api/v1/contexts/replay-case/events")
                        .param("after", Long.toString(last)))
                .andExpect(request().asyncStarted()).andReturn().getResponse();
        assertThat(stream.getContentAsString()).isEmpty();
        bus.publish(event("other", "other-message"));
        bus.publish(event("_default", "local-message"));
        assertThat(stream.getContentAsString()).contains("local-message").doesNotContain("other-message");
        assertThat(replay(last, 0)).hasSize(1);
    }

    private TaskEvent event(String tenant, String message) {
        return new TaskEvent(0L, tenant, "replay-case", "task", "one",
                TaskState.COMPLETED, message, null, Instant.now());
    }

    private List<Long> replay(long after, long lastId) throws Exception {
        var response = mvc.perform(get("/api/v1/contexts/replay-case/events")
                        .param("after", Long.toString(after))
                        .header("Last-Event-ID", Long.toString(lastId)))
                .andExpect(request().asyncStarted()).andReturn().getResponse();
        return Pattern.compile("(?m)^id:(\\d+)").matcher(response.getContentAsString())
                .results().map(m -> Long.valueOf(m.group(1))).toList();
    }
}
