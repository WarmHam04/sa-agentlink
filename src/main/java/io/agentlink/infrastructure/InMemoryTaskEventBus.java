package io.agentlink.infrastructure;

import io.agentlink.application.TaskEventBus;
import io.agentlink.domain.TaskEvent;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

@Component
@ConditionalOnProperty(name = "agentlink.persistence.mode", havingValue = "memory", matchIfMissing = true)
public class InMemoryTaskEventBus implements TaskEventBus {
    private final AtomicLong sequence = new AtomicLong();
    private record StreamKey(String tenantId, String contextId) {}

    private static final class Channel {
        final ArrayDeque<TaskEvent> history = new ArrayDeque<>();
        final CopyOnWriteArrayList<SseEmitter> subscribers = new CopyOnWriteArrayList<>();
    }

    private final Map<StreamKey, Channel> channels = new ConcurrentHashMap<>();
    private final int historyLimit;

    public InMemoryTaskEventBus(@Value("${agentlink.events.history-limit:1000}") int historyLimit) {
        if (historyLimit < 0) throw new IllegalArgumentException("negative history limit");
        this.historyLimit = historyLimit;
    }

    @Override
    public TaskEvent publish(TaskEvent event) {
        Channel channel = channels.computeIfAbsent(
                new StreamKey(event.tenantId(), event.contextId()), ignored -> new Channel());
        synchronized (channel) {
            TaskEvent sequenced = event.withOffset(sequence.incrementAndGet());
            channel.history.addLast(sequenced);
            if (channel.history.size() > historyLimit) channel.history.removeFirst();
            for (SseEmitter emitter : channel.subscribers) {
                if (!send(emitter, sequenced)) channel.subscribers.remove(emitter);
            }
            return sequenced;
        }
    }

    @Override
    public SseEmitter subscribe(String contextId, long afterOffset) {
        return subscribe("_default", contextId, afterOffset);
    }

    @Override
    public SseEmitter subscribe(String tenantId, String contextId, long afterOffset) {
        SseEmitter emitter = new SseEmitter(0L);
        Channel channel = channels.computeIfAbsent(
                new StreamKey(tenantId, contextId), ignored -> new Channel());
        emitter.onCompletion(() -> channel.subscribers.remove(emitter));
        emitter.onTimeout(() -> channel.subscribers.remove(emitter));
        emitter.onError(ignored -> channel.subscribers.remove(emitter));
        // Register and replay under the same lock as publication to avoid duplicate or reordered events.
        synchronized (channel) {
            for (TaskEvent event : channel.history) {
                if (event.offset() > afterOffset && !send(emitter, event)) return emitter;
            }
            channel.subscribers.add(emitter);
        }
        return emitter;
    }

    private boolean send(SseEmitter emitter, TaskEvent event) {
        try {
            emitter.send(SseEmitter.event()
                    .id(Long.toString(event.offset()))
                    .name("task-status")
                    .data(event));
            return true;
        } catch (IOException | IllegalStateException failure) {
            emitter.completeWithError(failure);
            return false;
        }
    }
}
