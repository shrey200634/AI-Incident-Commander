<div align="center">

#  AI Incident Commander

### Autonomous AI-Powered Incident Management Platform

[![CI](https://github.com/shrey200634/AI-Incident-Commander/actions/workflows/ci.yml/badge.svg)](https://github.com/shrey200634/AI-Incident-Commander/actions/workflows/ci.yml)
[![Deploy](https://github.com/shrey200634/AI-Incident-Commander/actions/workflows/deploy.yml/badge.svg)](https://github.com/shrey200634/AI-Incident-Commander/actions/workflows/deploy.yml)
[![Java 21](https://img.shields.io/badge/Java-21-ED8B00?logo=openjdk&logoColor=white)](https://openjdk.org/projects/jdk/21/)
[![Spring Boot 4.1](https://img.shields.io/badge/Spring%20Boot-4.1-6DB33F?logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![React 19](https://img.shields.io/badge/React-19-61DAFB?logo=react&logoColor=black)](https://react.dev/)
[![Kafka](https://img.shields.io/badge/Kafka-7.6-231F20?logo=apachekafka&logoColor=white)](https://kafka.apache.org/)
[![AWS](https://img.shields.io/badge/AWS-EC2_%7C_ECR_%7C_SSM-FF9900?logo=amazonaws&logoColor=white)](https://aws.amazon.com/)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://opensource.org/licenses/MIT)

**An event-driven, CQRS platform where an LLM agent investigates production incidents using live telemetry, proposes a fix, and waits for a human to approve it before anything is executed.**


Demo login: `admin` / *(password on request)*

</div>

---

## What it does, in one pass

1. A service starts failing. The agent polls Prometheus every 15 seconds and opens an incident on its own when the error rate or latency crosses a threshold.
2. The agent investigates. It calls read-only diagnostic tools against **live** Prometheus, Kafka and Redis, then writes a diagnosis quoting the figures it found.
3. It proposes one remediation: restart the service, scale it out, or clear its dead-letter queue. **It cannot execute anything.**
4. A human approves. Only then does the platform act on real infrastructure, and the result, success or failure, is recorded against the incident.

The whole flow is visible live in the dashboard over WebSocket, and every step is a Kafka event, so the audit trail is the system of record rather than a log file.

---

## Architecture at a glance

```mermaid
graph LR
    subgraph Internet
        U["👤 Browser"]
    end
    subgraph EC2["AWS EC2 — m7i-flex.large"]
        NG["nginx + React SPA"]
        GW["API Gateway :8080<br/>JWT · rate limit"]
        CMD["Command Service :8081<br/>write side"]
        QRY["Query Service :8082<br/>read side + WebSocket"]
        AGT["Agent Service :8083<br/>LLM + tools"]
        NTF["Notification :8084"]
        K["Kafka"]
        DB["MySQL"]
        R["Redis"]
        P["Prometheus"]
        DT["demo-target<br/>(the patient)"]
    end
    subgraph AWS["AWS services"]
        ECR["ECR<br/>container images"]
        SSM["Parameter Store<br/>secrets"]
        S3["S3<br/>deploy config"]
    end
    subgraph LLM["AI providers"]
        GEM["Gemini 2.5 Flash"]
        GRQ["Groq LLaMA 3.3"]
    end

    U -->|:80| NG
    NG -->|/api/*| GW
    GW --> CMD & QRY & AGT
    CMD -->|events| K
    K --> QRY & AGT & NTF
    QRY -->|STOMP| NG
    AGT -->|PromQL| P
    AGT -->|AdminClient| K
    AGT -->|INFO| R
    AGT -->|primary / fallback| GEM & GRQ
    AGT -->|proposeAction| CMD
    CMD -->|docker.sock| DT
    P -->|scrape| DT
    EC2 -.->|instance role, no stored keys| ECR & SSM & S3
```

The server holds **no long-lived credentials**. It pulls images from ECR, secrets from Parameter Store and config from S3 using an EC2 instance role, and it has no access to GitHub.

---

## Table of Contents

- [Deployment & Infrastructure](#-deployment--infrastructure)
- [CI/CD Pipeline](#-cicd-pipeline)
- [Testing](#-testing)
- [Key Features](#-key-features)
- [High-Level Design](#-high-level-design-hld)
- [Low-Level Design](#-low-level-design-lld)
- [Service Breakdown](#-service-breakdown)
- [Security](#-security)
- [Known Limitations](#-known-limitations)
- [Running Locally](#-running-locally)
- [API Reference](#-api-reference)
- [Tech Stack](#️-tech-stack)

---

## ☁️ Deployment & Infrastructure

The platform runs on a single AWS EC2 instance in `ap-south-1` (Mumbai), with images, secrets and configuration all held in AWS services rather than on the machine.

| Concern | How it is handled |
|:---|:---|
| **Container images** | Built in CI, tagged with the git commit hash, stored in **Amazon ECR** (7 repositories, scan-on-push enabled) |
| **Compute** | One **EC2** `m7i-flex.large` (2 vCPU, 8 GB) running 17 containers via Docker Compose |
| **Secrets** | 11 encrypted **SSM Parameter Store** SecureStrings under `/aic/prod/`, fetched at deploy time into a `chmod 600` env file. Never in git, never in S3, never in the image |
| **Deploy config** | Compose file and observability configs in a private **S3** bucket |
| **Server access** | **Session Manager** only. No SSH port open, no key pair exists |
| **Server identity** | An EC2 **instance role** with exactly three grants: read one S3 prefix, read `/aic/prod/*` parameters, pull from ECR |
| **Network** | Security group allows **80** and **443** from anywhere. Database, Kafka, Redis and every backend service port are unreachable from outside |
| **Addressing** | A fixed **Elastic IP**, so the instance can be stopped and started without the link changing |

### Why it's built this way

**No credentials on the server.** The classic shortcut is to copy an AWS access key onto the machine. That key never expires and usually has far more power than the job needs. The instance role issues short-lived credentials that AWS rotates automatically, and its policy names three specific actions.

**No credentials in GitHub either.** See the pipeline section below.

**Secrets separate from configuration.** Config files that are useful but not sensitive live in S3. Passwords and API keys live in Parameter Store, encrypted, pulled fresh on each deploy and written to a file only the owner can read.

**Least privilege, repeated.** The server role grants three actions. The pipeline role grants five. The application's database user is `aic_app`, scoped to one database, not `root`. The remediation engine only acts on an allowlist of service names.

---

## 🔁 CI/CD Pipeline

Two GitHub Actions workflows, in `.github/workflows/`.

### `ci.yml` — runs on every pull request

| Job | Checks |
|:---|:---|
| `backend` (×6, parallel) | `./gradlew test` in each Gradle project |
| `frontend` | `npm ci`, lint, production build |
| `secrets-scan` | gitleaks across the full git history |

Nothing deploys here. This only answers: is this change safe to merge?

### `deploy.yml` — runs on every push to `main`

```mermaid
graph LR
    A["Merge to main"] --> B["Build 7 images<br/>in parallel"]
    B --> C["Push to ECR<br/>tagged :commit-sha"]
    C --> D{"⏸ Manual<br/>approval"}
    D -->|approved| E["Upload config to S3"]
    E --> F["SSM: run deploy.sh<br/>on the server"]
    F --> G["Poll site until<br/>HTTP 200"]
```

### Authentication without stored keys

GitHub Actions authenticates to AWS using **OIDC**. On each run, GitHub issues a short-lived signed token stating which repository and branch it came from. AWS trusts GitHub's signature and exchanges that token for credentials valid for about an hour.

The trust policy pins it to exactly two subjects:

```
repo:<owner>/<repo>:ref:refs/heads/main
repo:<owner>/<repo>:environment:production
```

A run from a fork, another branch or another repository is refused. **There is no AWS access key stored in GitHub.**

### The approval gate

The deploy job targets a GitHub **environment** named `production` with required reviewers. Builds and image pushes happen automatically; touching the live server waits for a human to click Approve. The same philosophy as the application itself: automation proposes, a person approves.

### Rolling back

Every image is tagged with its commit hash and kept in ECR. To roll back, run the deploy workflow manually (`workflow_dispatch`) with an earlier tag.

---

## 🧪 Testing

29 unit tests, run on every pull request. Infrastructure is mocked, so the suite needs nothing running and finishes in seconds.

| Suite | Covers |
|:---|:---|
| `IncidentServiceTest` (24) | Approval records the verified user; approving or executing twice is idempotent; an unapproved action cannot execute; **a failed Docker call is recorded as a failure, not a success**; every allowed and rejected incident state transition |
| `AiServiceTest` (3) | Gemini answers; Groq takes over when Gemini fails; a clear error when both fail |
| `ProposeActionToolTest` (2) | A proposal reaches the right incident; two concurrent investigations never cross over |

```bash
cd Backend/command-service && ./gradlew test     # 24 tests
cd Backend/agent-service   && ./gradlew test     # 5 tests
```

---

##  Key Features

| Feature | Description |
|:---|:---|
| 🤖 **Autonomous investigation** | Gemini 2.5 Flash, falling back to Groq LLaMA 3.3, driving read-only diagnostic tools |
| 📊 **Real diagnostics** | Every tool reads a live system (Prometheus, Kafka AdminClient, Redis `INFO`). When a reading is unavailable the tool returns `UNKNOWN: <reason>` and the prompt instructs the model to treat that as missing evidence rather than guess |
| 🔎 **Automatic detection** | A scheduler polls Prometheus every 15 seconds and opens an incident when error rate or latency breaches a threshold, with a per-service cooldown |
| ✅ **Human-in-the-loop** | The agent can only propose. Approval is required, and the approver is taken from the verified JWT, never from the request body |
| 🐳 **Real remediation** | Approved actions restart containers, scale Compose services, or purge Kafka DLQ topics |
| ❌ **Honest failure reporting** | A failed Docker or Kafka call leaves the action unexecuted and surfaces the error, instead of recording a success |
| 🧪 **A target to break** | A bundled `demo-target` service with chaos switches for error rate and latency, so the whole loop can be demonstrated on demand |
| 🔄 **CQRS + event sourcing** | Strict write/read separation over Kafka, with per-incident event sequence numbers |
| 📡 **Full observability** | OpenTelemetry → Tempo (traces) + Loki (logs) + Prometheus (metrics), unified in Grafana |
| 💀 **DLQ admin** | Failed Kafka events persist to MySQL and can be inspected and replayed from the UI |
| 🛡️ **Idempotency** | Redis-backed idempotency keys on approve and execute |
| 🚦 **Rate limiting** | Bucket4j token bucket at the gateway: 10 requests/min on `/api/auth`, 300/min elsewhere |
| 🔐 **JWT auth** | BCrypt + HS256, stateless, enforced at the single gateway entry point |

---

## 🏗️ High-Level Design (HLD)

### Event-Driven Flow

```mermaid
sequenceDiagram
    participant DT as demo-target
    participant P as Prometheus
    participant AGT as Agent Service
    participant AI as Gemini / Groq
    participant CMD as Command Service
    participant K as Kafka
    participant QRY as Query Service
    actor Ops as 👤 Operator

    Note over DT: fault injected
    P->>DT: scrape /actuator/prometheus
    AGT->>P: poll every 15s
    AGT->>AGT: threshold breached
    AGT->>CMD: POST /api/incidents
    CMD->>K: incident.created
    K->>AGT: consume incident.created

    AGT->>AI: investigation prompt + tools
    AI->>AGT: getServiceHealth("demo-target")
    AGT->>P: PromQL
    AI->>AGT: getKafkaConsumerLag(...)
    AGT->>K: AdminClient
    AI->>AGT: proposeAction(RESTART_SERVICE, rationale)
    AGT->>CMD: POST .../actions
    CMD->>K: action.proposed
    K->>QRY: materialize read model
    QRY-->>Ops: STOMP push

    Ops->>CMD: approve (approver from JWT)
    Ops->>CMD: execute
    CMD->>DT: docker restart
    CMD->>K: action.executed
    Note over DT: fault cleared
```

### CQRS Pattern

```mermaid
graph LR
    subgraph Write["✏️ Command Service :8081"]
        W1["POST /api/incidents"]
        W2["POST .../approve"]
        W3["POST .../execute"]
        W4["POST .../rollback"]
        W5["PATCH .../status"]
    end
    subgraph Bus["📨 Kafka"]
        E1["incident.created"]
        E2["action.proposed"]
        E3["action.approved"]
        E4["action.executed"]
        E5["action.rolled_back"]
        E6["incident.escalated"]
        E7["incident.resolved"]
    end
    subgraph Read["📖 Query Service :8082"]
        R1["GET /api/query/incidents"]
        R2["GET .../{id}/detail"]
        R3["WebSocket /topic/incidents/*"]
    end
    Write -->|publish| Bus
    Bus -->|consume & materialize| Read
```

---

## 📐 Low-Level Design (LLD)

### Domain Models

```mermaid
erDiagram
    INCIDENT {
        Long id PK
        String serviceName "NOT NULL"
        String severity "NOT NULL"
        IncidentStatus status "NOT NULL (enum)"
        LocalDateTime createdAt
        LocalDateTime resolvedAt "nullable"
        String escalationReason "nullable"
    }
    REMEDIATION_ACTION {
        Long id PK
        Long incidentId FK
        String actionType "RESTART_SERVICE | SCALE_WORKER_PODS | CLEAR_DEAD_LETTER_QUEUE"
        String rationale "max 1000 chars"
        ActionStatus status "NOT NULL (enum)"
        String approvedBy "from verified JWT"
        LocalDateTime executedAt "nullable"
        Long rollbackOf "nullable — self FK"
        String previousState "for rollback"
        LocalDateTime createdAt
    }
    DLQ_RECORD {
        Long id PK
        String originalTopic
        String payload "TEXT — JSON"
        String errorMessage "TEXT"
        boolean replayed
        LocalDateTime createdAt
        LocalDateTime replayedAt "nullable"
    }
    NOTIFICATION_LOG {
        Long id PK
        Long incidentId FK
        String channel "EMAIL"
        String eventType
        String messageBody "TEXT"
        NotificationStatus status
        String failureReason "nullable"
        LocalDateTime createdAt
    }
    INCIDENT ||--o{ REMEDIATION_ACTION : "has many"
    INCIDENT ||--o{ NOTIFICATION_LOG : "triggers"
    REMEDIATION_ACTION ||--o| REMEDIATION_ACTION : "rollbackOf"
```

### Incident Lifecycle

```mermaid
stateDiagram-v2
    [*] --> NEW: created
    NEW --> INVESTIGATING: agent begins
    NEW --> ESCALATED
    INVESTIGATING --> ACTION_PROPOSED: agent proposes
    INVESTIGATING --> ESCALATED
    ACTION_PROPOSED --> WAITING_APPROVAL: human approves
    ACTION_PROPOSED --> ESCALATED
    WAITING_APPROVAL --> EXECUTING: human executes
    WAITING_APPROVAL --> INVESTIGATING: human rejects
    WAITING_APPROVAL --> ESCALATED
    EXECUTING --> MONITORING
    EXECUTING --> ROLLBACK: execution failed
    EXECUTING --> ESCALATED
    MONITORING --> RESOLVED: metrics healthy ✅
    MONITORING --> ROLLBACK: still degraded
    MONITORING --> ESCALATED
    ROLLBACK --> INVESTIGATING
    ROLLBACK --> ESCALATED
    RESOLVED --> [*]
    ESCALATED --> [*]

    note right of RESOLVED: terminal — resolvedAt set
    note right of ESCALATED: terminal — manual intervention
```

> All 81 status pairs are covered by a parameterised test, so the transitions above are enforced, not merely documented.

### AI Agent Reasoning Pipeline

```mermaid
graph TB
    KE["Kafka: incident.created"] --> EL["IncidentEventListener"]
    EL --> PR["Build prompt<br/>(service, severity, id)"]
    PR --> G["Gemini 2.5 Flash"]
    G -.->|on failure| Q["Groq LLaMA 3.3"]

    subgraph DT["DiagnosticTools — read only, shared"]
        T1["getServiceHealth(service)"]
        T2["getServiceUptime(service)"]
        T3["getKafkaConsumerLag(group)"]
        T4["getDeadLetterQueueDepth(service)"]
        T5["getRedisMemoryStats()"]
    end
    subgraph PT["ProposeActionTool — one per incident"]
        T6["proposeAction(type, rationale)"]
    end

    G --> DT & PT
    Q --> DT & PT
    T1 & T2 -->|PromQL| PROM["Prometheus"]
    T3 & T4 -->|AdminClient| KAF["Kafka"]
    T5 -->|INFO| RED["Redis"]
    T6 -->|HTTP| CMD["Command Service"]
```

Two design points worth noting:

- **`UNKNOWN` instead of guessing.** If a source is unreachable, the tool returns `UNKNOWN: <reason>`, and the prompt tells the model to treat it as missing evidence. An agent that invents a number is worse than one that admits it doesn't know.
- **The acting tool is scoped per incident.** The five read-only tools are a shared singleton; `ProposeActionTool` is constructed per incident with that incident's id as a `final` field. Two incidents investigated concurrently cannot propose onto each other.

### Circuit Breaker

```mermaid
stateDiagram-v2
    [*] --> CLOSED
    CLOSED --> OPEN: failure rate ≥ 50% (window = 10)
    OPEN --> HALF_OPEN: after 30s
    OPEN --> OPEN: serve cached snapshot (stale = true)
    HALF_OPEN --> CLOSED: 3 trial calls succeed
    HALF_OPEN --> OPEN: any trial fails
```

### Dead Letter Queue Pipeline

```mermaid
sequenceDiagram
    participant K as Kafka Topic
    participant C as Consumer
    participant DLR as PersistingDeadLetterRecoverer
    participant DB as MySQL dlq_records
    participant UI as DLQ Admin page
    actor Admin as 👤 Operator

    K->>C: deliver
    C->>C: processing fails
    C->>DLR: error handler
    DLR->>DB: persist (topic, payload, error, replayed=false)
    DLR->>K: forward to {topic}.dlq
    Admin->>UI: open DLQ Admin
    UI->>UI: GET /api/admin/dlq
    Admin->>UI: Replay
    UI->>K: re-publish to original topic
    UI->>DB: replayed=true
```

---

## 🔧 Service Breakdown

### Command Service (`:8081`) — write side

| Endpoint | Method | Description |
|:---|:---:|:---|
| `/api/incidents` | `POST` | Create an incident |
| `/api/incidents/{id}` | `GET` | Get by id |
| `/api/incidents/{id}/status` | `PATCH` | Escalate / resolve |
| `/api/incidents/{id}/actions` | `POST` | Propose a remediation |
| `/api/incidents/{id}/actions/{actionId}/approve` | `POST` | Approve (idempotent) |
| `/api/incidents/{id}/actions/{actionId}/reject` | `POST` | Reject |
| `/api/incidents/{id}/actions/{actionId}/execute` | `POST` | Execute (idempotent) |
| `/api/incidents/{id}/actions/{actionId}/rollback` | `POST` | Compensating rollback |

**Execution engine:**

| Action | Handler | Effect |
|:---|:---|:---|
| `RESTART_SERVICE` | `DockerExecutionService` | Restarts the container through the Docker socket |
| `SCALE_WORKER_PODS` | `DockerExecutionService` | Reads the target's Compose labels and runs `docker compose --scale service=N`, including against a different Compose project mounted read-only |
| `CLEAR_DEAD_LETTER_QUEUE` | `KafkaAdminService` | Backs up and purges a DLQ topic |

If the underlying call fails, the action is **not** marked executed and the incident does not advance.

### Query Service (`:8082`) — read side

| Endpoint | Method |
|:---|:---:|
| `/api/query/incidents` | `GET` |
| `/api/query/incidents/active` | `GET` |
| `/api/query/incidents/{id}` | `GET` |
| `/api/query/incidents/{id}/detail` | `GET` |
| `/api/query/incidents/status/{status}` | `GET` |
| `/api/query/incidents/severity/{severity}` | `GET` |
| `/api/query/incidents/service/{name}` | `GET` |
| `/api/query/incidents/{id}/actions` | `GET` |
| `/api/admin/dlq` | `GET` |
| `/api/admin/dlq/all` | `GET` |
| `/api/admin/dlq/{id}/replay` | `POST` |

WebSocket destinations: `/topic/incidents/{id}` and `/topic/incidents/active`.

### Agent Service (`:8083`) — the brain

| Tool | Reads from | Returns |
|:---|:---|:---|
| `getServiceHealth(service)` | Prometheus | up/down, error rate %, average latency ms, staleness |
| `getServiceUptime(service)` | Prometheus | minutes since last start, to correlate with a recent deploy |
| `getKafkaConsumerLag(group)` | Kafka AdminClient | messages waiting, across all partitions |
| `getDeadLetterQueueDepth(service)` | Kafka AdminClient | messages sitting in `<service>.dlq` |
| `getRedisMemoryStats()` | Redis `INFO` | used memory, max memory, evicted keys |
| `proposeAction(type, rationale)` | — | the only tool that changes anything, and only proposes |

**PromQL used:**

```promql
# error rate (%)
sum(rate(http_requests_total{job="svc",status=~"5.."}[5m]))
  / sum(rate(http_requests_total{job="svc"}[5m])) * 100

# average latency (s)
sum(rate(http_request_duration_seconds_sum{job="svc"}[5m]))
  / sum(rate(http_request_duration_seconds_count{job="svc"}[5m]))
```

### demo-target (`:8090`) — the patient

A small Spring Boot service that exists to be broken, so the loop is demonstrable without a second project.

| Endpoint | Purpose |
|:---|:---|
| `GET /work` | The normal workload; generates request metrics |
| `POST /chaos/errors?rate=0.5` | Fail that fraction of requests |
| `POST /chaos/latency?ms=800` | Add that delay to every request |
| `POST /chaos/reset` | Clear all faults |
| `GET /chaos` | Current fault state |

It generates its own steady traffic, and the chaos state is held **in memory only**, so restarting the container genuinely cures the fault. That is what makes the agent's restart a real fix rather than a staged one.

In production it is bound to `127.0.0.1`, so the chaos switches are not reachable from the internet.

### Notification Service (`:8084`)

| Kafka topic | Email |
|:---|:---|
| `action.proposed` | 🚨 Incident Created \| #ID |
| `action.rolled_back` | ↩ Action Rolled Back \| Incident #ID |
| `incident.escalated` | 🔥 Incident Escalated \| Incident #ID |

### API Gateway (`:8080`) — the only door

| Route | Target |
|:---|:---|
| `/api/auth/**` | Local — login, JWT issuance |
| `/api/incidents/**` | Command Service |
| `/api/query/**` | Query Service |
| `/api/agent/**` | Agent Service |
| `/api/admin/**` | Query Service (DLQ admin) |
| `/v3/api-docs/**`, `/swagger-ui/**` | Local — aggregated OpenAPI |

---

## 🔐 Security

### Authentication

```mermaid
sequenceDiagram
    actor User as 👤
    participant UI as React SPA
    participant GW as API Gateway
    participant SVC as Downstream service

    User->>UI: username + password
    UI->>GW: POST /api/auth/login
    GW->>GW: BCrypt verify
    GW-->>UI: { token }
    UI->>UI: store in sessionStorage

    UI->>GW: request + Authorization: Bearer <JWT>
    GW->>GW: strip any inbound X-Auth-User
    GW->>GW: validate signature + expiry
    GW->>SVC: proxy + X-Auth-User: <verified username>
    SVC-->>UI: 200
```

1. **Login** — credentials verified with BCrypt against users defined in configuration, seeded from `ADMIN_USERNAME` / `ADMIN_PASSWORD`.
2. **Token** — HS256 JWT, 1-hour expiry, signed with `JWT_SECRET`. **There is no default secret**; the gateway refuses to start if the variable is missing, which is deliberate. Failing loudly beats running on a secret anyone can read in the repository.
3. **Identity propagation** — `JwtAuthFilter` wraps every request to **discard any inbound `X-Auth-User` header** and set it to the username it just verified. Downstream services read the approver from that header. A client cannot approve an action under someone else's name.
4. **Stateless** — no server-side sessions; each request is authenticated from its token alone.
5. **Auto-logout** — the SPA's Axios interceptor clears the token on any 401 and redirects to login.

### What's protected

| Path | Access |
|:---|:---|
| `/api/auth/**` | Public (rate limited to 10/min) |
| `/actuator/**` | Public — health and Prometheus scraping |
| `/v3/api-docs/**`, `/swagger-ui/**` | Public |
| Everything else | Valid JWT required |

### One door only

Earlier revisions let traffic reach the services without passing the gateway. Both routes are closed:

- `nginx.conf` previously forwarded `/api/admin` and `/test` straight to the services. It now has a single `location /api/` that points at the gateway. The unauthenticated `/test/ai` endpoint, which invoked the LLM, is gone.
- `docker-compose.yml` previously published ports 18081–18084 plus MySQL, Redis and Kafka on the host. Those `ports:` blocks are removed; containers reach each other over the Docker network only.

### Rate limiting

Bucket4j token bucket in `RateLimitFilter`, ahead of JWT validation, so it also protects the login endpoint.

- `/api/auth/**`: 10 requests/minute
- everything else: 300 requests/minute
- keyed per client IP from `X-Forwarded-For`
- returns `429` with `Retry-After`; successful responses carry `X-RateLimit-Remaining`

Storage is an in-memory map, which is fine for a single gateway instance and would need a shared store behind a load balancer.

### Secrets

| Where | What |
|:---|:---|
| Local development | `.env`, gitignored, from `.env.example` |
| Production | 11 SSM Parameter Store SecureStrings under `/aic/prod/` |
| CI/CD | Nothing. OIDC issues short-lived credentials per run |
| Git history | Scanned by gitleaks on every pull request |

Production secrets are generated fresh, not copied from the development machine, and the application connects to MySQL as `aic_app`, scoped to one database, rather than as `root`.

---

## ⚠️ Known Limitations

Stated plainly, because knowing where the edges are matters more than pretending there aren't any.

| Limitation | Detail |
|:---|:---|
| **Docker socket access** | `command-service` mounts `/var/run/docker.sock`, which is effectively root on the host. A service-name allowlist limits what can be targeted, but an application admin is close to a host admin. A production design would put remediation behind a separate, narrowly scoped executor |
| **Trust boundary at the gateway only** | Downstream services do not independently verify the JWT; they trust traffic from the gateway. Acceptable because their ports are unreachable from outside, but mTLS or a shared secret would be defence in depth |
| **Single `ADMIN` role** | No `VIEWER` role yet, so any authenticated user can approve and execute. The `403` handler is wired and ready for role rules |
| **Single-node Kafka and MySQL** | One broker, one database, no replication. Suitable for a demo, not for durability |
| **Events published inside the write transaction** | A crash between the database commit and the Kafka publish would lose the event. The correct fix is the transactional outbox pattern |
| **In-memory rate limiting** | Resets on restart and is not shared across gateway replicas |
| **HTTP, not HTTPS** | The current deployment serves plain HTTP on an IP address. Certificates require a domain name; a Caddy + Let's Encrypt setup is the planned fix |
| **No LLM budget cap** | Each incident triggers model calls with no daily ceiling. Fine while access is restricted, a gap if opened up |
| **Event sequence counter is in memory** | Per-incident sequence numbers reset on restart, which can make the read side discard updates for incidents open at that moment |

---

## 🚀 Running Locally

### Prerequisites

- Docker and Docker Compose
- Java 21 — only if building outside Docker
- Node 18+ — only for frontend hot reload

### 1. Clone and configure

```bash
git clone https://github.com/shrey200634/AI-Incident-Commander.git
cd AI-Incident-Commander
cp .env.example .env
```

Fill in `.env`:

```env
# Gateway auth — no defaults, the gateway will not start without these
ADMIN_USERNAME=admin
ADMIN_PASSWORD=choose_something_strong
JWT_SECRET=generate_with_openssl_rand_base64_48

# MySQL
DB_USERNAME=aic_app
DB_PASSWORD=choose_something_strong
MYSQL_ROOT_PASSWORD=choose_something_strong
MYSQL_DATABASE=incident_commander

# AI providers
GEMINI_API_KEY=...
GROQ_API_KEY=...

# Email alerts
MAIL_USERNAME=you@gmail.com
MAIL_PASSWORD=app_password
ALERT_EMAIL=recipient@example.com

# What the agent watches
PROMETHEUS_URL=http://aic-prometheus:9090
MONITORED_SERVICES=demo-target
ANOMALY_LATENCY_THRESHOLD_MS=500
```

Generate a real JWT secret:

```bash
openssl rand -base64 48
```

### 2. Start everything

```bash
docker compose up --build -d
```

17 containers: MySQL, Redis, Zookeeper, Kafka, five Spring Boot services, `demo-target`, the React frontend behind nginx, OTel Collector, Tempo, Loki, Prometheus and Grafana.

| Service | URL |
|:---|:---|
| Dashboard | http://localhost:5174 |
| Grafana | http://localhost:3001 |
| Prometheus | http://localhost:9091 |
| Swagger (gateway) | http://localhost:18080/swagger-ui.html |

### 3. Watch the whole loop

```bash
# break the demo service
curl -X POST "http://localhost:8090/chaos/errors?rate=0.5"
```

Within a minute or two an incident appears on its own. Open it, read the agent's rationale, approve the proposed restart, execute it, then confirm the fault is gone:

```bash
curl http://localhost:8090/chaos      # errorRate back to 0.0
```

To clear it by hand instead:

```bash
curl -X POST http://localhost:8090/chaos/reset
```

---

## 📡 API Reference

### Log in

```bash
curl -X POST http://localhost:18080/api/auth/login \
  -H "Content-Type: application/json" \
  -d '{"userName": "admin", "password": "your_password"}'

export TOKEN="<paste the accessToken from the response above>"```

### Create an incident

```bash
curl -X POST http://localhost:18080/api/incidents \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"serviceName": "demo-target", "severity": "SEV1"}'
```

### Approve an action

```bash
curl -X POST http://localhost:18080/api/incidents/1/actions/1/approve \
  -H "Authorization: Bearer $TOKEN" \
  -H "X-Idempotency-Key: $(uuidgen)"
```

No body. The approver comes from your token, not from the request.

### Execute an action

```bash
curl -X POST http://localhost:18080/api/incidents/1/actions/1/execute \
  -H "Authorization: Bearer $TOKEN" \
  -H "X-Idempotency-Key: $(uuidgen)"
```

### Escalate

```bash
curl -X PATCH http://localhost:18080/api/incidents/1/status \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"targetStatus": "ESCALATED", "reason": "Rollback attempts failed"}'
```

### Replay a DLQ record

```bash
curl -X POST http://localhost:18080/api/admin/dlq/1/replay \
  -H "Authorization: Bearer $TOKEN"
```

---

## 🛠️ Tech Stack

| Layer | Technologies |
|:---|:---|
| **Backend** | Java 21, Spring Boot 4.1, Spring AI, Spring Cloud Gateway, Spring Security, jjwt, BCrypt, springdoc-openapi |
| **Messaging & data** | Apache Kafka 7.6, MySQL 8.0, Redis 7 |
| **Resilience** | Resilience4j circuit breaker, Bucket4j rate limiting, Redis idempotency keys |
| **AI** | Google Gemini 2.5 Flash (primary), Groq LLaMA 3.3 70B (fallback), Spring AI `@Tool` calling |
| **Frontend** | React 19, Vite, React Router 7, Axios, STOMP.js + SockJS, Lucide |
| **Observability** | OpenTelemetry Collector, Grafana Tempo, Grafana Loki, Prometheus, Grafana |
| **Infrastructure** | Docker Compose, nginx, AWS EC2, ECR, S3, SSM Parameter Store, IAM roles, Elastic IP |
| **CI/CD** | GitHub Actions, OIDC federation, gitleaks, environment approval gates |
| **Testing** | JUnit 5, Mockito, parameterised tests |

---

## 📁 Project Structure

```
AI-Incident-Commander/
├── .github/workflows/
│   ├── ci.yml                        # tests + lint + secret scan on every PR
│   └── deploy.yml                    # build → ECR → approval → SSM deploy
├── scripts/
│   ├── push-images.ps1               # manual image build and push
│   └── create-parameters.ps1         # seed SSM Parameter Store
├── docker-compose.yml                # local stack (builds from source)
├── docker-compose.prod.yml           # server stack (runs images from ECR)
├── aic-prometheus.yml                # scrape config
├── otel-collector-config.yml         # OTLP → Tempo / Loki
├── tempo.yml  ·  loki-config.yml  ·  alerts.yml
├── grafana/provisioning/             # datasources + dashboards
│
├── Backend/
│   ├── api-gateway/                  # security perimeter, JWT, rate limit (:8080)
│   ├── command-service/              # CQRS write side, execution engine (:8081)
│   ├── query-service/                # CQRS read side, WebSocket, DLQ admin (:8082)
│   ├── agent-service/                # LLM + DiagnosticTools + anomaly watcher (:8083)
│   └── notification-service/         # email alerts (:8084)
│
├── demo-target/                      # the service the agent monitors and fixes (:8090)
│
└── Frontend/                         # React 19 SPA, served by nginx
```

---

<div align="center">

**Built with Spring AI, Apache Kafka, React and AWS**

*AI Incident Commander — automation proposes, a human approves.*

</div>