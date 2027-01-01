package io.agentlink.application;

import io.agentlink.domain.AgentCard;
import io.agentlink.domain.AgentTask;
import io.agentlink.domain.Artifact;
import io.agentlink.domain.HandoffSnapshot;
import io.agentlink.domain.TaskEvent;
import io.agentlink.domain.TaskState;
import io.agentlink.domain.Workflow;
import io.agentlink.infrastructure.AgentLinkTelemetry;
import io.agentlink.infrastructure.AgentQuotaExhaustedException;
import io.agentlink.infrastructure.WorkspaceStateInspector;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.context.Scope;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;

@Service
public class WorkflowOrchestrator {
    @Value("${agentlink.scheduler.slots:0}")
    int schedulerSlots;

    @Value("${agentlink.scheduler.policy:FULL}")
    AdaptiveScheduler.Policy policy = AdaptiveScheduler.Policy.FULL;
    private final DispatchLoad pressure = new DispatchLoad();
    java.util.function.LongSupplier schedulerClock = System::nanoTime;
    private final LatencyHistory history = new LatencyHistory();

    private final AgentDirectory directory;
    private final AgentInvoker invoker;
    private final WorkflowStore store;
    private final TaskEventBus eventBus;
    private final WorkflowValidator validator;
    private final Executor executor;
    private final ConcurrentMap<String, Workflow> activeWorkflows = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, CompletableFuture<Artifact>> activeTasks = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, WorkflowLease> activeLeases = new ConcurrentHashMap<>();
    private final WorkflowLeaseManager leaseManager;
    private final String instanceId;
    private final Duration leaseTtl;
    private final AgentLinkTelemetry telemetry;
    private final TenantControlPlane tenantControlPlane;
    private final WorkspaceStateInspector workspaceInspector;
    private final Duration defaultQuotaCooldown;
    private final Counter workflowCreated;
    private final Counter taskCompleted;
    private final Counter taskFailed;
    private final Counter taskCanceled;
    private final Counter taskFailover;

    public WorkflowOrchestrator(
            AgentDirectory directory,
            AgentInvoker invoker,
            WorkflowStore store,
            TaskEventBus eventBus,
            WorkflowValidator validator,
            Executor executor,
            MeterRegistry meterRegistry,
            WorkflowLeaseManager leaseManager,
            AgentLinkTelemetry telemetry,
            TenantControlPlane tenantControlPlane,
            String instanceId,
            Duration leaseTtl
    ) {
        this(
                directory, invoker, store, eventBus, validator, executor, meterRegistry,
                leaseManager, telemetry, tenantControlPlane, new WorkspaceStateInspector(null),
                instanceId, leaseTtl, Duration.ofHours(5)
        );
    }

    @Autowired
    public WorkflowOrchestrator(
            AgentDirectory directory,
            AgentInvoker invoker,
            WorkflowStore store,
            TaskEventBus eventBus,
            WorkflowValidator validator,
            @Qualifier("agentExecutionExecutor") Executor executor,
            MeterRegistry meterRegistry,
            WorkflowLeaseManager leaseManager,
            AgentLinkTelemetry telemetry,
            TenantControlPlane tenantControlPlane,
            WorkspaceStateInspector workspaceInspector,
            @Value("${agentlink.cluster.instance-id:${random.uuid}}") String instanceId,
            @Value("${agentlink.cluster.workflow-lease-ttl:PT30S}") Duration leaseTtl,
            @Value("${agentlink.runtimes.quota-cooldown:PT5H}") Duration defaultQuotaCooldown
    ) {
        this.directory = directory;
        this.invoker = invoker;
        this.store = store;
        this.eventBus = eventBus;
        this.validator = validator;
        this.executor = executor;
        this.leaseManager = leaseManager;
        this.instanceId = instanceId;
        this.leaseTtl = leaseTtl;
        this.telemetry = telemetry;
        this.tenantControlPlane = tenantControlPlane;
        this.workspaceInspector = workspaceInspector == null ? new WorkspaceStateInspector(null) : workspaceInspector;
        this.defaultQuotaCooldown = defaultQuotaCooldown == null ? Duration.ofHours(5) : defaultQuotaCooldown;
        this.workflowCreated = meterRegistry.counter("agentlink.workflows.created");
        this.taskCompleted = meterRegistry.counter("agentlink.task.completed");
        this.taskFailed = meterRegistry.counter("agentlink.task.failed");
        this.taskCanceled = meterRegistry.counter("agentlink.task.canceled");
        this.taskFailover = meterRegistry.counter("agentlink.task.failover");
    }

    public WorkflowView create(CreateWorkflowCommand command) {
        validator.validate(command.nodes());
        String contextId = command.contextId() == null || command.contextId().isBlank()
                ? UUID.randomUUID().toString()
                : command.contextId();
        tenantControlPlane.policyForWrite(command.tenantId());
        Workflow existing = store.findForTenant(command.tenantId(), contextId).orElse(null);
        if (existing != null) {
            if (existing.sameDefinition(command.goal(), command.nodes())) {
                return WorkflowView.from(existing);
            }
            throw new IllegalArgumentException("contextId already exists with a different workflow definition");
        }
        long routingEpoch = tenantControlPlane.admitWorkflow(command.tenantId(), contextId);
        Workflow workflow = new Workflow(
                command.tenantId(), routingEpoch, contextId, command.goal(), command.nodes()
        );
        Workflow stored;
        try {
            stored = store.saveIfAbsent(workflow);
        } catch (RuntimeException failure) {
            tenantControlPlane.releaseWorkflow(command.tenantId(), contextId);
            throw failure;
        }
        if (stored != workflow) {
            if (stored.tenantId().equals(command.tenantId())
                    && stored.sameDefinition(command.goal(), command.nodes())) {
                return WorkflowView.from(stored);
            }
            if (!stored.tenantId().equals(command.tenantId())) {
                tenantControlPlane.releaseWorkflow(command.tenantId(), contextId);
            }
            throw new IllegalArgumentException("contextId already exists with a different workflow definition");
        }
        WorkflowLease lease = leaseManager.acquire(contextId, instanceId, leaseTtl)
                .orElseThrow(() -> new WorkflowLeaseUnavailableException(contextId));
        activeLeases.put(contextId, lease);
        telemetry.startWorkflow(workflow.tenantId(), contextId, workflow.goal(), workflow.tasks().size());
        workflow.tasks().forEach(task -> publish(task, "task submitted"));
        workflowCreated.increment();
        activeWorkflows.put(contextId, workflow);
        schedule(workflow, Map.of());
        return WorkflowView.from(workflow);
    }

    /**
     * Resumes a partially completed Workflow from durable checkpoint state after coordinator restart.
     * Completed upstream Tasks keep their persisted Artifacts without re-execution; interrupted in-flight
     * Tasks receive a HandoffSnapshot containing workspace progress and are re-scheduled.
     */
    public WorkflowView resumeFromCheckpoint(Workflow workflow, WorkflowLease lease) {
        activeLeases.put(workflow.contextId(), lease);
        activeWorkflows.put(workflow.contextId(), workflow);
        telemetry.startWorkflow(workflow.tenantId(), workflow.contextId(), workflow.goal(), workflow.tasks().size());

        Map<String, HandoffSnapshot> recoveryHandoffs = new HashMap<>();
        synchronized (workflow) {
            for (AgentTask task : workflow.tasks()) {
                if (task.state() == TaskState.WORKING || task.state() == TaskState.INPUT_REQUIRED) {
                    String previousAgent = task.prepareForCheckpointResume();
                    String prevId = previousAgent == null || previousAgent.isBlank() ? "interrupted-core" : previousAgent;
                    recoveryHandoffs.put(task.spec().nodeId(), new HandoffSnapshot(
                            prevId,
                            "checkpoint",
                            "coordinator_restart",
                            List.of("interrupted_before_checkpoint_commit"),
                            workspaceInspector.summarize(task.spec()),
                            Instant.now()
                    ));
                    publish(task, "checkpoint recovery: resuming interrupted task");
                }
            }
            store.save(workflow, lease);
        }

        if (workflow.tasks().stream().allMatch(task -> task.state().terminal())) {
            releaseWorkflow(workflow);
            return WorkflowView.from(workflow);
        }
        schedule(workflow, Map.copyOf(recoveryHandoffs));
        return WorkflowView.from(workflow);
    }

    public WorkflowView get(String contextId) {
        return store.find(contextId).map(WorkflowView::from)
                .orElseThrow(() -> new WorkflowNotFoundException(contextId));
    }

    public WorkflowView get(String tenantId, String contextId) {
        return store.findForTenant(tenantId, contextId).map(WorkflowView::from)
                .orElseThrow(() -> new WorkflowNotFoundException(contextId));
    }

    public WorkflowView getByTaskId(String taskId) {
        return store.findByTaskId(taskId).map(WorkflowView::from)
                .orElseThrow(() -> new WorkflowNotFoundException(taskId));
    }

    public WorkflowView getByTaskId(String tenantId, String taskId) {
        return store.findByTaskIdForTenant(tenantId, taskId).map(WorkflowView::from)
                .orElseThrow(() -> new WorkflowNotFoundException(taskId));
    }

    public WorkflowView cancelByTaskId(String taskId) {
        Workflow workflow = activeWorkflows.values().stream()
                .filter(candidate -> candidate.tasks().stream().anyMatch(task -> task.id().equals(taskId)))
                .findFirst()
                .orElseGet(() -> store.findByTaskId(taskId)
                        .orElseThrow(() -> new WorkflowNotFoundException(taskId)));
        return cancel(workflow.contextId());
    }

    public WorkflowView cancelByTaskId(String tenantId, String taskId) {
        Workflow workflow = store.findByTaskIdForTenant(tenantId, taskId)
                .orElseThrow(() -> new WorkflowNotFoundException(taskId));
        return cancel(tenantId, workflow.contextId());
    }

    public WorkflowView cancel(String tenantId, String contextId) {
        Workflow active = activeWorkflows.get(contextId);
        if (active != null && !active.tenantId().equals(tenantId)) {
            throw new WorkflowNotFoundException(contextId);
        }
        if (active == null && store.findForTenant(tenantId, contextId).isEmpty()) {
            throw new WorkflowNotFoundException(contextId);
        }
        return cancel(contextId);
    }

    public WorkflowView cancel(String contextId) {
        Workflow workflow = activeWorkflows.get(contextId);
        if (workflow == null) {
            workflow = store.find(contextId).orElseThrow(() -> new WorkflowNotFoundException(contextId));
        }
        WorkflowLease lease = activeLeases.get(contextId);
        if (lease == null) {
            lease = leaseManager.acquire(contextId, instanceId, leaseTtl)
                    .orElseThrow(() -> new WorkflowLeaseUnavailableException(contextId));
            activeLeases.put(contextId, lease);
        }
        synchronized (workflow) {
            for (AgentTask task : workflow.tasks()) {
                if (!task.state().terminal()) {
                    task.transition(TaskState.CANCELED, "canceled by coordinator");
                    telemetry.endTask(task.id(), TaskState.CANCELED, null);
                    taskCanceled.increment();
                    publish(task, "task canceled");
                }
            }
            // Mark the whole graph first. Canceling a future may synchronously run its dependents.
            store.save(workflow, lease);
            for (AgentTask task : workflow.tasks()) {
                CompletableFuture<Artifact> future = activeTasks.remove(task.id());
                if (future != null && task.state() == TaskState.CANCELED) {
                    invoker.cancel(task.id());
                    future.cancel(true);
                }
            }
        }
        releaseWorkflow(workflow);
        return WorkflowView.from(workflow);
    }

    private void schedule(Workflow workflow, Map<String, HandoffSnapshot> initialHandoffs) {
        Map<String, CompletableFuture<Artifact>> futures = new HashMap<>();
        AdaptiveScheduler queue = schedulerSlots > 0 ? new AdaptiveScheduler(workflow, schedulerSlots, executor, policy) : null;
        workflow.tasks().forEach(task -> scheduleTask(workflow, task, futures, initialHandoffs, queue));
        if (queue != null) queue.start();
    }

    private CompletableFuture<Artifact> scheduleTask(
            Workflow workflow,
            AgentTask task,
            Map<String, CompletableFuture<Artifact>> futures,
            Map<String, HandoffSnapshot> initialHandoffs, AdaptiveScheduler queue
    ) {
        CompletableFuture<Artifact> existing = futures.get(task.spec().nodeId());
        if (existing != null) {
            return existing;
        }
        if (task.state() == TaskState.COMPLETED && task.artifact() != null) {
            CompletableFuture<Artifact> completed = CompletableFuture.completedFuture(task.artifact());
            futures.put(task.spec().nodeId(), completed);
            return completed;
        }
        if (task.state().terminal()) {
            CompletableFuture<Artifact> failed = CompletableFuture.failedFuture(
                    new IllegalStateException(task.error() == null ? "task already terminal" : task.error())
            );
            futures.put(task.spec().nodeId(), failed);
            return failed;
        }

        List<CompletableFuture<Artifact>> dependencies = task.spec().dependsOn().stream()
                .map(workflow::task)
                .map(dependency -> scheduleTask(workflow, dependency, futures, initialHandoffs, queue))
                .toList();

        HandoffSnapshot initialHandoff = initialHandoffs.get(task.spec().nodeId());
        var ready = CompletableFuture.allOf(dependencies.toArray(CompletableFuture[]::new));
        CompletableFuture<Artifact> future = queue == null
                ? ready.thenComposeAsync(ignored -> execute(workflow, task, dependencies, initialHandoff), executor)
                : ready.thenCompose(ignored -> queue.submit(task, () -> {
                    publish(task, "scheduler/dispatch rankMs=" + queue.priority(task));
                    return execute(workflow, task, dependencies, initialHandoff);
                }));

        activeTasks.put(task.id(), future);
        future.whenComplete((artifact, failure) -> {
            activeTasks.remove(task.id());
            if (failure != null && !task.state().terminal()) {
                String prefix = task.state() == TaskState.SUBMITTED ? "dependency failed: " : "";
                fail(workflow, task, prefix + rootMessage(failure));
            }
            if (workflow.tasks().stream().allMatch(candidate -> candidate.state().terminal())) {
                releaseWorkflow(workflow);
            }
        });
        futures.put(task.spec().nodeId(), future);
        return future;
    }

    private CompletableFuture<Artifact> execute(
            Workflow workflow,
            AgentTask task,
            List<CompletableFuture<Artifact>> dependencies,
            HandoffSnapshot initialHandoff
    ) {
        List<Artifact> inputs = new ArrayList<>();
        dependencies.forEach(future -> inputs.add(future.join()));

        Set<String> triedAgents = Collections.newSetFromMap(new ConcurrentHashMap<>());
        AgentCard firstCore;
        Runnable release;
        int prior;
        long score;
        synchronized (pressure) {
            firstCore = selectNextCore(workflow, task, triedAgents)
                    .orElseThrow(() -> new IllegalStateException(
                            "no healthy agent supports skill: " + task.spec().skill()));
            prior = pressure.count(firstCore);
            score = pressure.score(workflow, task, firstCore, false, policy, history);
            release = pressure.reserve(firstCore);
        }
        try {
            if (schedulerSlots > 0) {
                publish(task, "scheduler/select " + firstCore.id() + " affinityPct="
                        + AdaptiveScheduler.affinity(workflow, task, firstCore, policy)
                        + (policy == AdaptiveScheduler.Policy.LEAST_LOAD ? " loadPct=" : " costMs=")
                        + score + " inFlight=" + prior);
            }
            return attemptOnCore(workflow, task, List.copyOf(inputs), firstCore, initialHandoff, triedAgents, release);
        } catch (RuntimeException | Error ex) {
            release.run();
            throw ex;
        }
    }

    private CompletableFuture<Artifact> attemptOnCore(
            Workflow workflow,
            AgentTask task,
            List<Artifact> inputs,
            AgentCard agent,
            HandoffSnapshot handoff,
            Set<String> triedAgents, Runnable release
    ) {
        boolean firstAttempt = triedAgents.isEmpty();
        triedAgents.add(agent.id());
        synchronized (workflow) {
            if (task.state().terminal()) {
                release.run();
                return CompletableFuture.failedFuture(new IllegalStateException("task already terminal"));
            }
            task.assign(agent.id());
            if (task.state() == TaskState.SUBMITTED) {
                task.transition(TaskState.WORKING, null);
            }
            persist(workflow);
            if (handoff == null) {
                publish(task, "delegated to " + agent.id());
            } else {
                publish(task, "handoff to " + agent.id() + " from " + handoff.previousAgentId());
            }
        }

        long started = schedulerClock.getAsLong();
        CompletableFuture<Artifact> invocation;
        try (Scope ignored = telemetry.startTask(
                task.contextId(), task.id(), task.spec().nodeId(), task.spec().skill(), agent
        )) {
            invocation = invoker.invoke(
                            agent,
                            task.id(),
                            task.spec(),
                            inputs,
                            handoff,
                            event -> {
                                telemetry.runtimeEvent(task.id(), event);
                                publish(task, "runtime/" + event.runtime() + "/" + event.type()
                                        + ": " + event.message());
                            }
                    )
                    .toCompletableFuture();
        }

        CompletableFuture<Artifact> outcome = new CompletableFuture<>();
        invocation.handle((artifact, failure) -> {
            release.run();
            if (failure == null) {
                try {
                    synchronized (workflow) {
                        if (task.state().terminal()) {
                            outcome.completeExceptionally(new IllegalStateException("task already terminal"));
                            return null;
                        }
                        task.complete(artifact);
                        if (schedulerSlots > 0 && handoff == null) {
                            long elapsed = Duration.ofNanos(schedulerClock.getAsLong() - started).toMillis();
                            history.record(workflow.tenantId(), agent.id(), task.spec().skill(), elapsed);
                            history.record(workflow.tenantId(), agent.id(), AdaptiveScheduler.profile(task, agent), elapsed);
                        }
                        telemetry.endTask(task.id(), TaskState.COMPLETED, null);
                        taskCompleted.increment();
                        persist(workflow);
                        publish(task, "artifact produced");
                    }
                    outcome.complete(artifact);
                } catch (RuntimeException completionFailure) {
                    outcome.completeExceptionally(completionFailure);
                }
                return null;
            }

            Throwable cause = rootCause(failure);
            if (cause instanceof AgentQuotaExhaustedException quotaTrap && !task.state().terminal()) {
                Duration cooldown = quotaTrap.retryAfter().orElse(defaultQuotaCooldown);
                directory.cooldown(workflow.tenantId(), agent.id(), cooldown, quotaTrap.getMessage());
                if (failoverEnabled(task)) {
                    Optional<AgentCard> backup = selectNextCore(workflow, task, triedAgents);
                    if (backup.isPresent()) {

                        HandoffSnapshot snapshot = new HandoffSnapshot(
                                agent.id(),
                                quotaTrap.runtime(),
                                "quota_exhausted (" + cooldown + " cooldown)",
                                quotaTrap.completedSteps(),
                                workspaceInspector.summarize(task.spec()),
                                Instant.now()
                        );
                        long waitMs = cooldown.toMillis();
                        long local = pressure.score(workflow, task, agent, true, policy, history);
                        long remote = pressure.score(workflow, task, backup.get(), false, policy, history);
                        boolean wait = schedulerSlots > 0 && policy != AdaptiveScheduler.Policy.LEAST_LOAD && firstAttempt
                                && AdaptiveScheduler.waitPreferred(waitMs, local, remote);
                        if (schedulerSlots > 0 && policy == AdaptiveScheduler.Policy.LEAST_LOAD) {
                            publish(task, "scheduler/migrate immediate");
                        } else if (schedulerSlots > 0) {
                            publish(task, "scheduler/" + (wait ? "wait" : "migrate")
                                    + " waitMs=" + (waitMs + local) + " migrateMs=" + remote);
                        }
                        var timer = wait ? CompletableFuture.runAsync(() -> {},
                                CompletableFuture.delayedExecutor(waitMs + 10, java.util.concurrent.TimeUnit.MILLISECONDS))
                                : CompletableFuture.<Void>completedFuture(null);
                        timer.thenCompose(ignored -> {
                            if (task.state().terminal()) return CompletableFuture.<Artifact>failedFuture(
                                    new IllegalStateException("task already terminal"));
                            var target = wait ? directory.findById(workflow.tenantId(), agent.id())
                                    .filter(a -> a.supports(task.spec().skill())) : Optional.<AgentCard>empty();
                            AgentCard next = target.orElseGet(() -> directory.findById(workflow.tenantId(), backup.get().id())
                                    .filter(a -> a.supports(task.spec().skill()))
                                    .orElseThrow(() -> new IllegalStateException("backup unavailable")));
                            if (!next.id().equals(agent.id())) taskFailover.increment();
                            publish(task, "runtime/" + quotaTrap.runtime() + "/quota.exhausted: "
                                    + agent.id() + " cooled down for " + cooldown
                                    + "; migrating with logical PCB to " + next.id());
                            Runnable resumeRelease = pressure.reserve(next);
                            try {
                                return attemptOnCore(workflow, task, inputs, next, snapshot, triedAgents, resumeRelease);
                            } catch (RuntimeException | Error ex) {
                                resumeRelease.run();
                                throw ex;
                            }
                        })
                                .whenComplete((resumedArtifact, resumedFailure) -> {
                                    if (resumedFailure == null) {
                                        outcome.complete(resumedArtifact);
                                    } else {
                                        outcome.completeExceptionally(resumedFailure);
                                    }
                                });
                        return null;
                    }
                }
            }

            fail(workflow, task, rootMessage(failure));
            outcome.completeExceptionally(new CompletionException(cause));
            return null;
        }).exceptionally(callbackError -> {
            outcome.completeExceptionally(callbackError);
            return null;
        });
        return outcome;
    }

    private Optional<AgentCard> selectNextCore(Workflow workflow, AgentTask task, Set<String> triedAgents) {
        String tenantId = workflow.tenantId();
        String skill = task.spec().skill();
        String preferredAgentId = blankToNull(task.spec().metadata().get("agentId"));

        if (preferredAgentId != null && !triedAgents.contains(preferredAgentId)) {
            Optional<AgentCard> preferred = directory.findById(tenantId, preferredAgentId)
                    .filter(candidate -> candidate.supports(skill));
            if (preferred.isPresent()) {
                return preferred;
            }
            if (!failoverEnabled(task)) {
                return Optional.empty();
            }
            triedAgents.add(preferredAgentId);
            if (directory.isCoolingDown(tenantId, preferredAgentId)) {
                publish(task, "primary agent " + preferredAgentId + " in quota cooldown; selecting fallback core");
            }
        }

        for (String fallbackId : fallbackAgentIds(task)) {
            if (!triedAgents.contains(fallbackId)) {
                Optional<AgentCard> fallback = directory.findById(tenantId, fallbackId)
                        .filter(candidate -> candidate.supports(skill));
                if (fallback.isPresent()) {
                    return fallback;
                }
                triedAgents.add(fallbackId);
            }
        }

        if (dynamicFailoverAllowed(task, preferredAgentId)) {
            if (schedulerSlots > 0) {
                return directory.list(tenantId).stream()
                        .filter(a -> a.supports(skill) && !triedAgents.contains(a.id()))
                        .filter(a -> !directory.isCoolingDown(tenantId, a.id()))
                        .min(java.util.Comparator.<AgentCard>comparingLong(a ->
                                pressure.score(workflow, task, a, false, policy, history))
                                .thenComparingInt(AgentCard::load).thenComparing(AgentCard::id));
            }
            return directory.selectExcluding(tenantId, skill, triedAgents);
        }
        return Optional.empty();
    }

    private boolean failoverEnabled(AgentTask task) {
        String flag = blankToNull(task.spec().metadata().get("failover"));
        if ("false".equalsIgnoreCase(flag) || "none".equalsIgnoreCase(flag)) {
            return false;
        }
        if ("auto".equalsIgnoreCase(flag) || "true".equalsIgnoreCase(flag)) {
            return true;
        }
        return !fallbackAgentIds(task).isEmpty() || blankToNull(task.spec().metadata().get("agentId")) == null;
    }

    private boolean dynamicFailoverAllowed(AgentTask task, String preferredAgentId) {
        if (preferredAgentId == null) {
            return true;
        }
        String flag = blankToNull(task.spec().metadata().get("failover"));
        return "auto".equalsIgnoreCase(flag) || "true".equalsIgnoreCase(flag);
    }

    private List<String> fallbackAgentIds(AgentTask task) {
        String raw = blankToNull(task.spec().metadata().get("fallbackAgents"));
        if (raw == null) {
            return List.of();
        }
        Set<String> ordered = new LinkedHashSet<>();
        Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(id -> !id.isEmpty())
                .forEach(ordered::add);
        return List.copyOf(ordered);
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private void fail(Workflow workflow, AgentTask task, String message) {
        synchronized (workflow) {
            if (task.state().terminal()) return;
            task.transition(TaskState.FAILED, message);
            telemetry.endTask(task.id(), TaskState.FAILED, new IllegalStateException(message));
            taskFailed.increment();
            persist(workflow);
            publish(task, message);
        }
    }

    private void publish(AgentTask task, String message) {
        eventBus.publish(new TaskEvent(
                0L, workflowTenant(task.contextId()), task.contextId(), task.id(), task.spec().nodeId(), task.state(), message,
                task.artifact() == null ? null : task.artifact().id(), Instant.now()
        ));
    }

    private String workflowTenant(String contextId) {
        Workflow active = activeWorkflows.get(contextId);
        if (active != null) {
            return active.tenantId();
        }
        return store.find(contextId).map(Workflow::tenantId).orElse("_default");
    }

    private void persist(Workflow workflow) {
        synchronized (workflow) {
            WorkflowLease lease = activeLeases.get(workflow.contextId());
            if (lease == null) {
                store.save(workflow);
            } else {
                store.save(workflow, lease);
            }
        }
    }

    @Scheduled(fixedDelayString = "${agentlink.cluster.workflow-lease-renew-interval:10000}")
    public void renewLeases() {
        activeLeases.forEach((contextId, lease) -> leaseManager.renew(lease, leaseTtl)
                .ifPresentOrElse(
                        renewed -> {
                            activeLeases.replace(contextId, lease, renewed);
                            Workflow workflow = activeWorkflows.get(contextId);
                            if (workflow != null) {
                                tenantControlPlane.renewWorkflow(
                                        workflow.tenantId(), workflow.contextId(), leaseTtl.multipliedBy(2)
                                );
                            }
                        },
                        () -> abandonWorkflow(contextId, lease)
                ));
    }

    private void abandonWorkflow(String contextId, WorkflowLease lease) {
        if (!activeLeases.remove(contextId, lease)) {
            return;
        }
        telemetry.leaseLost(contextId, lease.fencingToken());
        Workflow workflow = activeWorkflows.remove(contextId);
        if (workflow != null) {
            workflow.tasks().forEach(task -> {
                invoker.cancel(task.id());
                CompletableFuture<Artifact> future = activeTasks.remove(task.id());
                if (future != null) {
                    future.cancel(true);
                }
                telemetry.endTask(task.id(), TaskState.FAILED,
                        new WorkflowLeaseLostException(contextId, lease.fencingToken()));
            });
        }
    }

    private void releaseWorkflow(Workflow workflow) {
        boolean wasActive = activeWorkflows.remove(workflow.contextId(), workflow);
        WorkflowLease lease = activeLeases.remove(workflow.contextId());
        if (lease != null) {
            leaseManager.release(lease);
        }
        if (wasActive || workflow.tasks().stream().allMatch(task -> task.state().terminal())) {
            tenantControlPlane.releaseWorkflow(workflow.tenantId(), workflow.contextId());
        }
        telemetry.endWorkflow(workflow.contextId(), workflowOutcome(workflow));
    }

    private TaskState workflowOutcome(Workflow workflow) {
        if (workflow.tasks().stream().anyMatch(task -> task.state() == TaskState.FAILED)) {
            return TaskState.FAILED;
        }
        if (workflow.tasks().stream().anyMatch(task -> task.state() == TaskState.REJECTED)) {
            return TaskState.REJECTED;
        }
        if (workflow.tasks().stream().anyMatch(task -> task.state() == TaskState.CANCELED)) {
            return TaskState.CANCELED;
        }
        return TaskState.COMPLETED;
    }

    private Throwable rootCause(Throwable failure) {
        Throwable current = failure;
        while ((current instanceof CompletionException || current instanceof java.util.concurrent.ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private String rootMessage(Throwable failure) {
        Throwable current = failure;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
    }
}
