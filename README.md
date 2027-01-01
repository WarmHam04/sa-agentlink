# SA-AgentLink

> A vendor-neutral multi-agent orchestration & adaptive A2A runtime for OpenAI Codex CLI, Google Antigravity (`agy`), Gemini CLI, Claude Code, and remote HTTP/SSE A2A agents.

[![CI](https://github.com/WarmHam04/sa-agentlink/actions/workflows/ci.yml/badge.svg)](https://github.com/WarmHam04/sa-agentlink/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Java](https://img.shields.io/badge/Java-17%2B-ED8B00.svg)](https://adoptium.net/)

**Quick links:** [Architecture](docs/architecture.md) · [Adaptive Scheduler](docs/scheduler.md) · [Paired Live Trials & Ablations](docs/trials.md) · [Release-Gate Replay](demo/replay.html) · [5h Quota Handoff Replay](demo/handoff-replay.html) · [Production Guide](docs/production.md)

SA-AgentLink lets independently deployed or locally installed agents collaborate without sharing private prompts, memory, or tool implementations. A coordinator submits a task graph; AgentLink discovers suitable agents, executes independent branches concurrently, passes upstream Artifacts into dependent tasks, and streams normalized progress events to clients.

The project deliberately separates two layers:

- **A2A semantic layer** — AgentCard, Skill, Task, Artifact, Context, state transitions, and event ordering.
- **Runtime adapter layer** — translates those semantics into Codex JSONL, Gemini stream-json, Claude Code stream-json, Antigravity stream-json, or remote A2A HTTP.

This prevents orchestration logic from depending on one vendor's session format or CLI flags.

## Interactive factory lab

[Open the local dashboard](src/main/resources/static/factory/index.html) after cloning, or serve it with
`python3 -m http.server 8765 --bind 127.0.0.1 --directory src/main/resources/static/factory`
and visit [localhost](http://127.0.0.1:8765/). No model account is needed to explore the page.

- Split a review across three child tasks, select a CLI and model per task, vary concurrency and simulate quota exhaustion.
- Export a workflow for the coordinator or replay the archived CLI runs across five policies.
- [实验与复现指南](docs/factory.md) · [raw traces](docs/runs/factory-live.json) · [summary](docs/runs/factory-summary.json).

![Factory simulator with independent workstations](docs/runs/factory.png)

Try the experimental policy with `--agentlink.scheduler.slots=2 --agentlink.scheduler.policy=FACTORY`.
It accounts for in-flight calls and updates duration estimates by declared model. Explicit routing
takes priority over cost. The offline simulator uses illustrative timings. The live benchmark
measures short source restoration tasks, with three workflows per policy.

## Desktop session handoff (macOS, opt in)

[Setup, privacy boundaries and tests](docs/session-relay.md). A thread-scoped watcher can start
Antigravity after a terminal Codex quota error. It transfers recent visible progress and a
filtered copy of the Git workspace. The continuation and review patch stay local in a separate
directory. This does not resume a vendor session or overwrite the original checkout.

## Adaptive scheduling (opt in)

Start the server with `--agentlink.scheduler.slots=2` for two concurrent tasks **per workflow**.
The default (0) retains the original parallel dispatch and immediate failover.
The scheduler estimates runtime from recent successful calls. It uses dependency history,
declared file overlap and instruction similarity to estimate context affinity.
See [policy settings](docs/scheduler.md) and [paired live trials and ablations](docs/trials.md).

```sh
mvn verify
python3 demo/summarize_trials.py --check   # verify 24 paired runs, 12 live DAGs (48/48 AST-checked) and 600 replays
python3 demo/handoff_demo.py --adaptive   # critical path + long interruption
python3 demo/short_reset.py               # short interruption + affinity

# Optional authenticated runs. These consume provider quota.
python3 demo/handoff_demo.py --live-pair
python3 demo/short_reset.py --live
```

## Run Codex and Antigravity together

[中文演示与验收说明](demo/README.md) · [Download the standalone replay](https://raw.githubusercontent.com/WarmHam04/sa-agentlink/main/demo/replay.html) · [Workflow JSON](examples/codex-antigravity.json)

A synthetic release gate exercises two real CLI runtimes. Codex selects the active production policy, Antigravity aggregates two test batches, and a separate Codex invocation consumes both artifacts. The final task receives no threshold or pass counts in its own instruction.

![Recorded workflow with two overlapping branches and a dependent release decision](demo/preview.png)

The recorded run produced **HOLD** (93 of 100 passed, minimum 95%). The two branches finished at 9.138 s and 10.565 s. The decision started at 10.566 s and completed at 19.523 s. The client received 34 workflow events across one deliberate reconnect. This measures one execution, excluding planning and startup.

```sh
# JDK 21, Maven 3.8+, Python 3.9+. No model account needed for the first command.
sh demo/launch.sh
# Opt in to authenticated model calls. These consume provider quota.
sh demo/launch.sh --live
sh demo/launch.sh --live --plan
```

The optional Codex planner proposes dependency edges for three approved steps. The client rejects unexpected nodes or dependencies. Live mode pins the two providers and disables demo agents. It checks duplicate submissions, individual task and artifact IDs, SSE replay, both upstream answers and the final decision. Find the sanitized trace in `target/live.json`. To view the recorded trace without running any code against a model, open `demo/replay.html` locally.

## Quota-aware heterogeneous core handoff (Codex 5h limit → Antigravity)

[Offline handoff replay](demo/handoff-replay.html) · [Workflow JSON](examples/codex-agy-handoff.json) · [Handoff & Python A2A verifier](demo/handoff_demo.py) · [Daily CLI guard](demo/quota_guard.py) · [Benchmark](demo/benchmark.py)

AgentLink treats heterogeneous runtimes as execution cores managed by an OS-style scheduler. When a primary core (such as `codex-cli`) hits its 5-hour usage window or an HTTP `429` trap mid-task:

1. **Trap classification & core cooldown** — `QuotaSignalClassifier` identifies quota/rate-limit signals from JSONL error frames or a bounded, secret-redacted `stderr` tail, aborts wasteful same-core retries, and places the exhausted core into cooldown (`cooldown_until`, default `PT5H`) in memory or PostgreSQL. Subsequent workflows automatically bypass the cooling-down core until its window resets.
2. **Logical PCB (`HandoffSnapshot`)** — because vendor-internal CoT and cloud session registers are opaque across vendors, AgentLink captures portable progress from durable state: completed DAG upstream `Artifact`s, sanitized JSONL step breadcrumbs emitted prior to interruption, and on-disk workspace state (`git status --short` + `git diff --stat`) via `WorkspaceStateInspector`.
3. **Seamless continuation & cross-language A2A verification** — the orchestrator migrates the live Task to the backup core (e.g., `agy --add-dir <workdir> --mode accept-edits`) with the `HandoffSnapshot` injected, preserves partial edits on disk, and streams the final artifact to downstream peers (including a 3-node Python StateGraph HTTP A2A streaming auditor).

```sh
# Deterministic end-to-end verification (no cloud API keys needed)
python3 demo/handoff_demo.py

# Simulate Codex 5h quota exhaustion after partial edit and resume with real local agy CLI
python3 demo/handoff_demo.py --live-agy

# Daily helper: run a real repository task on Codex with automatic failover to Antigravity
python3 demo/quota_guard.py --workspace /path/to/repo --write --prompt "Finish the failing test and verify"

# Reproducible 8-way fan-out, SSE replay, and cross-core failover benchmark
python3 demo/benchmark.py
```

## Why this is different from sub-agents inside one coding tool

A built-in sub-agent usually lives inside one product and inherits its runtime, authentication, and conversation model. AgentLink treats each runtime as an opaque peer:

```text
                            +------------------+
                            |   Coordinator    |
                            +---------+--------+
                                      |
                                submit Task DAG
                                      |
                         +------------v------------+
                         |       SA-AgentLink      |
                         | discovery / state / SSE |
                         +--+----------+----------++
                            |          |          |
                    JSONL   |  JSONL   | JSONL    | A2A HTTP
                     +------v-+  +-----v----+ +---v------+  +-------------+
                     | Codex  |  | Gemini   | | Claude   |  | Remote A2A  |
                     | CLI    |  | / agy    | | Code     |  | Agent       |
                     +--------+  +----------+ +----------+  +-------------+
```

Agents exchange Messages, task status, and Artifacts. They do not need access to another agent's internal chain of thought, memory store, or tools.

## Implemented capabilities

- AgentCard/Skill registration and routing by capability, health, load, or explicit `agentId`.
- Validated Task DAGs with cycle detection, parallel fan-out, dependency barriers, failure propagation, and Artifact injection.
- Context-level idempotency: replaying the same definition with the same `contextId` returns the existing workflow.
- Task state constraints and immutable terminal states.
- SSE TaskEvent stream with monotonic offsets and replay after reconnect.
- Optional PostgreSQL snapshots, durable event replay, restart recovery, and an at-least-once transactional Outbox.
- Normalized Task index for exact Task lookup, snapshot compare-and-set updates, and fenced PostgreSQL execution leases that prevent two coordinators from owning the same Workflow.
- PostgreSQL-backed cluster Agent Registry with TTL heartbeats, stale-entry pruning, revision tracking, Skill indexes, and node-local routing for process/local adapters.
- Runtime Adapter SPI with safe argument lists—no shell command interpolation.
- Safe defaults: Codex read-only sandbox, Gemini/Claude/agy plan mode, validated working directory, process timeout, and bounded Artifact size.
- Bounded retries with exponential backoff (`maxAttempts`, 1–5), plus quota-trap detection (`AgentQuotaExhaustedException`), core cooldown windows (`PT5H` default), and cross-runtime `HandoffSnapshot` ("Logical PCB") continuation across shared Git workspaces.
- Configurable startup recovery (`agentlink.persistence.recovery-strategy`): conservative `fail` mode or `checkpoint` DAG resume that reuses persisted `COMPLETED` upstream Artifacts without re-execution.
- Remote A2A HTTP invocation, Agent Card discovery, inbound A2A endpoints, outbound SSE streaming, W3C trace-context propagation, and remote Task cancellation.
- A2A blocking/immediate send, SSE streaming, Task lookup/cancel, plus cancel propagation to local CLI processes.
- Prometheus metrics and Spring Boot health probes.
- OpenTelemetry Workflow/Task spans with runtime events, Agent attributes, failure status, lease-loss events, and OTLP-compatible exporters.
- Optional OAuth2 Resource Server mode with JWT/OIDC validation and operation-specific scopes.
- At-least-once Webhook, Kafka, and RocketMQ Outbox publishers with multi-node claim ownership and retry diagnostics.
- JWT tenant-claim ABAC across Workflow, Task, event replay, Outbox, and tenant/private Agent registration; system Agents remain explicitly shared.
- PostgreSQL fixed-window request limits, daily Workflow quotas, and serialized active-Workflow reservations with expiry/renewal.
- Exponential Outbox retry, tenant-scoped dead-letter queues, administrator replay, and `Retry-After` responses for admission rejection.
- Per-tenant home-region routing with optimistic routing epochs and a fenced, administrator-controlled failover operation.
- SSRF protection for remote Agent endpoints; private networks are denied by default.

## Runtime support

| Runtime | Transport | Progress | Default permission | Status |
|---|---|---|---|---|
| OpenAI Codex CLI | `codex exec --json` | JSONL | `read-only` | Implemented |
| Google Gemini CLI | `--output-format stream-json` | JSONL | `plan` | Implemented |
| Anthropic Claude Code | `--output-format stream-json` | JSONL | `plan` | Implemented |
| Google Antigravity `agy` | `--print --output-format stream-json` | step events + validated result | `plan` | Live demo |
| Remote A2A agent | HTTP `message:send` / `message:stream` | final + SSE events | AgentCard-defined | Inbound + outbound implemented |
| Codex app-server | JSON-RPC/JSONL | rich item/turn events | configurable | Planned |
| A2A streaming | HTTP SSE | incremental status | AgentCard-defined | Bidirectional implemented |
| Durable webhook | Outbox + signed HTTP | event envelope | deployment policy | Implemented |
| Kafka | Transactional Outbox + producer ack | JSON event envelope | broker ACL | Implemented |
| RocketMQ 5.x | Transactional Outbox + gRPC producer | JSON event envelope | broker ACL | Implemented |

The adapter table describes code support, not a claim that every vendor CLI is installed or authenticated in every deployment.

## Verify a workflow without API keys

Run this from the project root with JDK 21 and Maven:

```bash
mvn -B -ntp -Dtest=WorkflowOrchestratorIntegrationTest,WorkflowReplayIntegrationTest test
```

| Scenario | What the tests check |
| --- | --- |
| Two independent tasks feed a writer | The final artifact includes both inputs |
| An upstream skill is missing | Its dependent produces no artifact, while an independent task finishes |
| A request is submitted twice | The same context and definition retain the original task IDs |
| A cycle is submitted | The workflow is rejected |
| An SSE client reconnects | The cursor skips consumed events and live updates stay within the tenant |

For `GET /api/v1/contexts/{contextId}/events`, the server supports both
`?after=42` and the browser's `Last-Event-ID: 42` header. When both are
present, the larger offset wins. Save the last processed event ID per
tenant and workflow. Offsets may have gaps. The in-memory demo retains
up to 1,000 events per stream by default and loses them on restart.
Reconcile against the workflow endpoint after a restart or a long gap.
These tests use local demo agents and do not establish cross-node delivery,
exactly-once processing, or model quality.

## Quick start

Requirements: Java 17+ and Maven 3.8+.

```bash
git clone git@github.com:WarmHam04/sa-agentlink.git
cd sa-agentlink
mvn test
mvn spring-boot:run
```

The API listens on `http://localhost:8096`.

```bash
# Local demo agents plus detected CLI runtimes
curl http://localhost:8096/api/v1/agents

# Dependency-aware local demo workflow
curl -X POST http://localhost:8096/api/v1/workflows \
  -H 'Content-Type: application/json' \
  --data @examples/workflow.json

# Cross-runtime workflow: Codex + Gemini -> Claude
curl -X POST http://localhost:8096/api/v1/workflows \
  -H 'Content-Type: application/json' \
  --data @examples/cross-runtime-workflow.json
```

Use the returned `contextId` to query the workflow or stream events:

```bash
curl http://localhost:8096/api/v1/workflows/{contextId}
curl -N 'http://localhost:8096/api/v1/contexts/{contextId}/events?after=0'
```

The SSE `id` is the event offset. Reconnect with the last received value in `after` to replay missed events.

### Durable mode

Memory mode is the zero-configuration default. For restart-safe workflows and events, start PostgreSQL and AgentLink together:

```bash
docker compose up --build
```

Add a second coordinator against the same database with the optional cluster profile:

```bash
docker compose --profile cluster up --build
```

Or point a locally started process at PostgreSQL:

```bash
AGENTLINK_PERSISTENCE_MODE=jdbc \
AGENTLINK_JDBC_URL=jdbc:postgresql://localhost:55432/agentlink \
AGENTLINK_JDBC_USERNAME=agentlink \
AGENTLINK_JDBC_PASSWORD=agentlink \
mvn spring-boot:run
```

Flyway owns the schema. Workflow snapshots, the normalized Task index, Registry leases, cooldown windows, execution leases, ordered Task events, and Outbox claims are persisted in the same database. Existing snapshots are backfilled into the Task index on startup. By default (`AGENTLINK_RECOVERY_STRATEGY=fail`), interrupted non-terminal tasks are moved to `FAILED` after acquiring the Workflow lease; setting `AGENTLINK_RECOVERY_STRATEGY=checkpoint` enables DAG checkpoint recovery, preserving `COMPLETED` upstream Artifacts and resuming interrupted or pending downstream nodes with a workspace `HandoffSnapshot`.

For a cluster, start multiple application instances against the same PostgreSQL database and give every instance a stable unique ID:

```bash
AGENTLINK_INSTANCE_ID=agentlink-a SERVER_PORT=8096 ... java -jar agentlink.jar
AGENTLINK_INSTANCE_ID=agentlink-b SERVER_PORT=8097 ... java -jar agentlink.jar
```

Each node renews its registered AgentCards. `local://` and `process://` Agents are routable only by their owner node; HTTP A2A Agents can be selected cluster-wide. A fencing token is checked on every leased Workflow write, so an expired owner cannot overwrite a newer owner.

## Selecting a runtime

Each task declares a portable Skill. Set `metadata.agentId` only when a workflow intentionally requires a particular runtime:

```json
{
  "nodeId": "codex-review",
  "skill": "code-review",
  "instruction": "Review the repository without changing files.",
  "dependsOn": [],
  "metadata": {
    "agentId": "codex-cli",
    "sandbox": "read-only",
    "workingDirectory": ".",
    "maxAttempts": "2"
  }
}
```

Without `agentId`, AgentLink chooses a healthy AgentCard supporting the requested Skill and prefers lower load.

## Registering a remote A2A agent

Discover a standard Agent Card:

```bash
curl -X POST http://localhost:8096/api/v1/agents/discover \
  -H 'Content-Type: application/json' \
  -d '{"cardUrl":"https://agent.example.com/.well-known/agent-card.json"}'
```

Private and loopback Agent endpoints are rejected by default. For an explicitly trusted local development network only:

```bash
AGENTLINK_ALLOW_PRIVATE=true mvn spring-boot:run
```

Set the corresponding property as shown in [application.yml](src/main/resources/application.yml); do not enable it on an Internet-facing deployment without an outbound proxy or network policy.

AgentLink itself is discoverable at `/.well-known/agent-card.json`. It supports blocking/immediate requests at `/a2a/message:send`, SSE status updates at `/a2a/message:stream`, and Task lookup/cancel at `/a2a/tasks/{taskId}` and `/a2a/tasks/{taskId}:cancel`. An external coordinator can select an internal Skill through request metadata without knowing which local or remote runtime will execute it.

For durable outbound integration, set `agentlink.outbox.webhook.url` and optionally `agentlink.outbox.webhook.secret`. Delivered envelopes carry an `Idempotency-Key`; signed deliveries use `X-AgentLink-Signature: sha256=...`. Receivers must deduplicate because the relay intentionally uses at-least-once delivery. The same private-network SSRF policy used for remote agents applies to webhook targets.

Kafka and RocketMQ use the same durable envelope and aggregate ID as the message key. A relay node first claims rows with PostgreSQL `FOR UPDATE SKIP LOCKED`, waits for the broker acknowledgement, and only then marks them published:

```bash
# Kafka
SPRING_KAFKA_BOOTSTRAP_SERVERS=kafka:9092 \
AGENTLINK_OUTBOX_KAFKA_TOPIC=agentlink.events java -jar agentlink.jar

# RocketMQ 5.x gRPC
AGENTLINK_OUTBOX_ROCKETMQ_ENDPOINTS=proxy:8081 \
AGENTLINK_OUTBOX_ROCKETMQ_TOPIC=agentlink-events java -jar agentlink.jar
```

### OAuth2/OIDC

The default `permit-all` mode is for local development. An Internet-facing deployment should enable JWT validation against its OIDC issuer:

```bash
AGENTLINK_SECURITY_MODE=oauth2 \
SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUER_URI=https://id.example.com/realms/agentlink \
java -jar agentlink.jar
```

Tokens use these scopes: `agentlink.execute`, `agentlink.read`, `agentlink.cancel`, `agentlink.agents.read`, `agentlink.agents.write`, `agentlink.metrics`, and `agentlink.admin`. Health, info, and the public Agent Card remain unauthenticated.

Every OAuth2 request below the AgentLink API must also carry a valid tenant claim (default claim name: `tenant_id`). Resource queries include that tenant boundary and return `404` for another tenant's IDs. A token with `agentlink.admin` may deliberately act for another tenant by adding `X-AgentLink-Tenant`; ordinary tokens cannot override their claim.

Administrator APIs include:

```text
GET  /api/v1/admin/tenant-policy
PUT  /api/v1/admin/tenant-policy
POST /api/v1/admin/tenant-policy:failover
GET  /api/v1/admin/outbox/dead-letters
POST /api/v1/admin/outbox/dead-letters/{outboxId}:replay
```

All are tenant-scoped. In OAuth2 mode they require `agentlink.admin`.

### OpenTelemetry

The service creates a parent Workflow span and child Task spans, attaches normalized runtime events, and injects W3C `traceparent` into outbound A2A calls. Export with standard OpenTelemetry variables:

```bash
OTEL_TRACES_EXPORTER=otlp \
OTEL_EXPORTER_OTLP_ENDPOINT=http://otel-collector:4318 \
OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf \
java -jar agentlink.jar
```

## Configuration

| Property | Default | Purpose |
|---|---|---|
| `AGENTLINK_WORKSPACE_ROOT` | process working directory | Maximum filesystem scope for CLI agents |
| `agentlink.runtimes.timeout` | `PT10M` | Per CLI execution timeout |
| `agentlink.runtimes.max-artifact-chars` | `100000` | Maximum stored output size |
| `agentlink.runtimes.bootstrap-cli` | `true` | Auto-register detected CLIs |
| `agentlink.security.allow-private-agent-networks` | `false` | Allow private/loopback remote A2A endpoints |
| `AGENTLINK_PERSISTENCE_MODE` | `memory` | Set to `jdbc` for PostgreSQL snapshots/events/Outbox |
| `AGENTLINK_JDBC_URL` | `jdbc:postgresql://localhost:5432/agentlink` | Durable store JDBC URL |
| `AGENTLINK_INSTANCE_ID` | random UUID | Stable, unique cluster member ID |
| `AGENTLINK_REGION` | `local` | Region identity used by tenant write routing |
| `agentlink.cluster.workflow-lease-ttl` | `PT30S` | Workflow ownership lease duration |
| `agentlink.cluster.agent-registration-ttl` | `PT45S` | Agent Registry registration lifetime |
| `agentlink.outbox.webhook.url` | unset | Enable durable webhook delivery when configured |
| `AGENTLINK_OUTBOX_KAFKA_TOPIC` | unset | Enable Kafka Outbox publisher |
| `SPRING_KAFKA_BOOTSTRAP_SERVERS` | unset | Kafka bootstrap servers |
| `AGENTLINK_OUTBOX_ROCKETMQ_ENDPOINTS` | unset | RocketMQ 5.x proxy endpoint |
| `AGENTLINK_OUTBOX_ROCKETMQ_TOPIC` | unset | Enable RocketMQ Outbox publisher |
| `AGENTLINK_SECURITY_MODE` | `permit-all` | Set to `oauth2` for JWT/OIDC enforcement |
| `AGENTLINK_TENANT_CLAIM` | `tenant_id` | JWT claim containing the tenant ID |
| `AGENTLINK_DEFAULT_TENANT` | `_default` | Development tenant in `permit-all` mode |
| `agentlink.tenancy.rate-bucket-retention` | `P2D` | Retention for distributed fixed-window counters |
| `agentlink.tenancy.maintenance-interval` | `3600000` | Expired reservation/counter cleanup interval in milliseconds |
| `SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUER_URI` | unset | Trusted OIDC issuer |
| `OTEL_TRACES_EXPORTER` | `none` | OpenTelemetry trace exporter, for example `otlp` |

Tenant limits are stored in `agentlink_tenant_policy`. Defaults are 600 requests/minute, 10,000 Workflows/day, and 100 concurrently reserved Workflows. Configure them through the administrator API; rejected requests return `429` and `Retry-After`.

### Load and fault testing

The repository includes a constant-arrival-rate k6 scenario with executable latency/error thresholds:

```bash
k6 run -e RATE=5 -e DURATION=30s tests/load/workflow-smoke.js
```

For deterministic PostgreSQL network faults, start the Toxiproxy profile and initialize the proxy:

```bash
docker compose -f compose.yaml -f compose.chaos.yaml --profile chaos up -d postgres toxiproxy
tests/chaos/postgres-toxic.sh init
tests/chaos/postgres-toxic.sh latency   # add latency
tests/chaos/postgres-toxic.sh cut       # simulate partition
tests/chaos/postgres-toxic.sh reset
```

Run the application against `jdbc:postgresql://localhost:15432/agentlink`. See [docs/multi-region.md](docs/multi-region.md) for the failover contract.

## Architecture

```text
io.agentlink.domain          portable collaboration model and invariants
io.agentlink.application     orchestration use cases and infrastructure ports
io.agentlink.infrastructure runtime adapters, registry, workflow store, event bus
io.agentlink.api             REST/SSE endpoints and validation
```

See [docs/architecture.md](docs/architecture.md) for consistency rules, [docs/production.md](docs/production.md) for deployment guidance, and [docs/multi-region.md](docs/multi-region.md) for regional ownership and failover.

## Current limitations

This is a production-oriented control-plane baseline, not a turnkey global platform. PostgreSQL remains the coordination authority and the implemented regional model is single-writer per tenant, not multi-primary consensus. Registry membership is lease-based rather than backed by Kubernetes/Consul discovery. Kafka and RocketMQ delivery remains at-least-once, so consumers must deduplicate by Outbox ID. Automatic retries cannot prove that an arbitrary external Agent action is idempotent. A2A push-notification registration, durable cross-service streaming cursors, a management UI, and published long-duration soak/chaos results remain future work.

## Contributing

Issues and focused pull requests are welcome. Read [CONTRIBUTING.md](CONTRIBUTING.md) and [SECURITY.md](SECURITY.md) before contributing.

## License

[MIT](LICENSE)
