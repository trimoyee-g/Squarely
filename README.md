<div align="center">

# Squarely

**Split expenses, track recurring bills, and settle up with two-party acknowledgement —
a trusted shared record without exchanging payment screenshots.**

Split a bill any way you like — equal, exact, percentages, shares — and it becomes a running
ledger of who owes whom. Settling isn't one person clicking "paid": the payer claims it, the
receiver confirms or disputes it, and only then does the balance clear.

[![Java](https://img.shields.io/badge/Java-17-orange?style=flat-square&logo=openjdk)](https://openjdk.org/projects/jdk/17/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.3.5-green?style=flat-square&logo=springboot)](https://spring.io/projects/spring-boot)
[![Spring Cloud](https://img.shields.io/badge/Spring%20Cloud-2023.0.3-6DB33F?style=flat-square&logo=spring)](https://spring.io/projects/spring-cloud)
[![Apache Kafka](https://img.shields.io/badge/Kafka-3.7-231F20?style=flat-square&logo=apachekafka)](https://kafka.apache.org)
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-4169E1?style=flat-square&logo=postgresql)](https://www.postgresql.org)
[![React](https://img.shields.io/badge/React-18-blue?style=flat-square&logo=react)](https://react.dev)
[![TypeScript](https://img.shields.io/badge/TypeScript-5.6-3178C6?style=flat-square&logo=typescript)](https://www.typescriptlang.org)
[![CI](https://img.shields.io/github/actions/workflow/status/trimoyee-g/Squarely/docker.yml?branch=main&style=flat-square&logo=githubactions&logoColor=white&label=tests)](https://github.com/trimoyee-g/Squarely/actions/workflows/docker.yml)

</div>

## Screenshots

|                                                  |                                                    |
| ------------------------------------------------ | -------------------------------------------------- |
| ![Landing](docs/screenshots/landing.png)         | ![Dashboard](docs/screenshots/dashboard.png)       |
| ![Groups](docs/screenshots/groups.png)           | ![Group detail](docs/screenshots/group-detail.png) |
| ![Settlements](docs/screenshots/settlements.png) | ![Recurring](docs/screenshots/recurring.png)       |

## Architecture

```mermaid
flowchart TD
    spa["React SPA · Vite · TS · Tailwind<br/>:5173"]
    gw["gateway-service :8080<br/>routes · CORS · rate limit"]
    eureka["discovery-service :8761<br/>Eureka registry"]

    auth["auth-service :8081<br/>JWT · BCrypt · refresh"]
    expenses["expenses-service :8082<br/>groups · expenses · balances · settlements"]
    notif["notification-service :8084<br/>recurring bills · notifications"]

    kafka(["Kafka (KRaft)"])
    pg[("PostgreSQL 16<br/>one instance · 3 DBs, one login each<br/>auth · expenses · notify")]

    spa --> gw
    gw -- "lb://" --> eureka
    auth & expenses & notif -. register .-> eureka

    gw --> auth & expenses & notif
    auth & expenses & notif --> pg
    expenses -- "username lookup" --> auth

    expenses -- "expense.added<br/>payment.claimed / acknowledged / disputed" --> kafka
    kafka --> notif
```

Two shared modules, neither deployable: `common` (JWT issue/validate, resource-server
security config, Kafka event contracts, global exception handler) and `outbox` (transactional
outbox — producers write events to a local table in the same transaction as the change, a
poller relays them to Kafka). Redis holds only ephemeral counters: the gateway's rate limiter
buckets and auth-service's failed-login throttle. Nothing durable lives there.

## Getting Started

**Prerequisites:** Docker + Compose. For local dev outside containers: JDK 17, Maven 3.9+, Node 18+.

**1. Configure secrets.** Copy the template and fill in every value:

```bash
cp .env.example .env
# SECURITY_JWT_SECRET must be >= 256 bits (32+ chars):
openssl rand -base64 48   # paste into SECURITY_JWT_SECRET
# and set each *_PASSWORD to its own value; every service has its own database login
```

**2. Bring up the whole stack** — infra (Postgres, Redis, Kafka), Eureka, gateway, and the three business services:

```bash
docker compose up --build
```

Services wait on healthchecks, so first boot takes a minute. The gateway is the only public
entrypoint: `http://localhost:8080`.

**3. Run the frontend** (dev server, proxies every API prefix to the gateway):

```bash
cd frontend
npm install
npm run dev            # http://localhost:5173
```

**Backend dev loop.** `mvn test` runs every module's suite. To run one service against the
compose infra, start only the infra containers and point the service at them via the
`SPRING_DATASOURCE_URL` / `SPRING_DATASOURCE_PASSWORD` / `SPRING_KAFKA_BOOTSTRAP_SERVERS` env vars (Kafka's host listener is
`localhost:29092`, Postgres `localhost:5432`).

## Services

| Service                  | Port (host → internal) | Owns                                                      | Responsibility                                                                                                                                                           |
| ------------------------ | ---------------------- | --------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| **discovery-service**    | 8761                   | in-memory registry                                        | Eureka server. Everything registers here; the gateway resolves `lb://` through it                                                                                        |
| **gateway-service**      | 8080                   | stateless                                                 | Single public entrypoint: path-prefix routes, CORS, Redis leaky-bucket rate limit keyed on the JWT subject (IP only for anonymous callers), fail-closed                  |
| **auth-service**         | 8081 → 8080            | `users`, `refresh_tokens`                                 | Signup/login, JWT issuance, rotating refresh tokens with family reuse-detection, per-account failed-login throttle, batch id → display-name lookup |
| **expenses-service**     | 8082 → 8080            | `groups`, `group_members`, `expenses`, `expense_splits`, `ledger_entries`, `settlements` | Groups, membership, split calculation (equal/exact/percent/shares), append-only ledger, balances, debt simplification, settlement state machine, idempotency, optimistic locking |
| **notification-service** | 8084 → 8080            | `notifications`, `recurring_rules`, `payment_obligations` | Kafka consumers, recurring-bill scheduler, in-app notifications, SSE stream                                                                                              |

Clients go through the gateway on `:8080`. The per-service host ports are published for
direct debugging only — and every service validates its own JWT, so the gateway is **not** a
trust boundary: it routes, throttles, and terminates CORS.

## Tech Stack

**Backend** — Java 17 · Spring Boot 3.3.5 · Spring Cloud 2023.0.3 (Gateway + Eureka +
LoadBalancer) · Spring Security with JJWT (symmetric HMAC; the secret's length picks
HS256/384/512) · Spring Data JPA · Flyway (`ddl-auto: validate` — Flyway owns the schema) ·
Kafka 3.7 (KRaft) · PostgreSQL 16 · Maven multi-module · Lombok.

**Frontend** — React 18 · TypeScript 5.6 · Vite 5 · Tailwind (dark only) · React Router v6 ·
TanStack Query v5 · Three.js on the landing page, lazy-loaded so the ~470 kB never ships to
the authenticated app · a hand-rolled `fetch` wrapper that refreshes the access token on 401.
No global state library, no design system — shared primitives in `ui.tsx` cover every page.

## Kafka Event Bus

Topics live in `common`'s `Topics`; consumers lock `spring.json.trusted.packages` to
`com.squarely.common.events`.

Every producer publishes through the `outbox` module: the event is written to a local
`outbox_entries` table inside the same transaction as the change, and a poller relays it to
Kafka (at-least-once, dead-letters poison rows). No change is ever durable without its event,
and none is sent if the transaction rolls back.

| Topic                  | Producer | Consumer(s)  | Purpose                                                                                                    |
| ---------------------- | -------- | ------------ | ---------------------------------------------------------------------------------------------------------- |
| `expense.added`        | expenses | notification | Participants notified                                                                                      |
| `payment.claimed`      | expenses | notification | Payer says "I've paid" → receiver asked to confirm                                                         |
| `payment.acknowledged` | expenses | notification | Receiver confirms → ledger entry written in the same transaction                                           |
| `payment.disputed`     | expenses | notification | Receiver rejects the claim → payer notified                                                                |

> `payment.due` is declared in `Topics` with a matching event record, but nothing ever sends
> it — dead wiring. Recurring due/overdue notifications are written in-process by
> notification-service's own scheduler.

## Project Structure

```
Squarely/
├── pom.xml                  # Maven parent — aggregates common, outbox, and the 5 services
├── docker-compose.yml       # Full stack: infra + registry + gateway + services
├── common/                  # Shared lib: events/ security/ web/ — not deployable
├── outbox/                  # Shared lib: transactional outbox (append + relay) — not deployable
├── discovery-service/       # :8761 — Eureka (@EnableEurekaServer)
├── gateway-service/         # :8080 — routes live in application.yml
├── auth-service/            # :8081 — api/ domain/ repo/ service/ + Flyway migrations
├── expenses-service/        # :8082 — group/ (split/ SplitCalculator), ledger/ (debt/, settlement/)
├── notification-service/    # :8084 — + recurring/ (RecurrenceCalculator, scheduler)
├── infra/                   # Dockerfile (parametrized by SERVICE), init-multi-db.sh
└── frontend/                # React SPA — api.ts, auth.tsx, ui.tsx, pages/
```

## Key Design Decisions

**Nothing materialised, everything derived.** Balances are computed from the append-only
`ledger_entries` on every read. Corrections are reversal rows, never edits — the ledger stays
a true audit trail.

**An expense and its debts are one transaction.** `addExpense` writes the expense and its
ledger entries together, so balances are correct the moment the request returns and one can't
exist without the other. Kafka only carries the notification.

**A valid token isn't enough; you have to be involved.** Only members can read a group's
balances and ledger, only the payer can open a settlement, and only the creditor can reverse
an entry. Group settlements also accept someone who has left but still has entries in that
group's ledger, otherwise their debts could never be cleared.

**User IDs are stored, names are looked up.** A username lives only in auth-service. Expenses
stores and returns user IDs, and the frontend resolves them to names in batches (`users.ts`),
so a rename has nothing to update. The one synchronous call is adding a member, which needs
the ID for a username: it runs outside any transaction, gives up within 3 seconds, and returns
a 503.

**Settlement is a state machine, not a status flag.** create → claim → acknowledge/dispute
routes through `SettlementStateMachine`. Acknowledging an already-settled payment is a 409;
only the receiver can acknowledge or dispute (403 for anyone else, payer included).
`@Version` on `settlements` means two concurrent acknowledgements can't both win.

**Idempotency lives in Postgres, not a cache.** `Idempotency-Key` is a UNIQUE column, and a
`(ref_type, ref_id, debtor, creditor)` UNIQUE constraint on ledger entries means one cause can
never be recorded twice.

**Refresh tokens are single-use, and reuse burns the family.** Only a SHA-256 hash is stored.
Rotation is an atomic conditional `UPDATE … WHERE revoked = false`, so concurrent refreshes
serialise and exactly one wins. Presenting an already-spent token means the chain leaked, so
the whole family is revoked. The revocation runs in `REQUIRES_NEW` **on purpose** — the
request ends in a 401, which rolls back its own transaction, and joining it would roll the
revocation back too, making reuse detection a silent no-op.

> **Client contract:** the server can't tell an attacker replaying a stolen token from a
> client firing two refreshes at once. It chooses strict, so clients must single-flight their
> refresh call and never blindly retry one whose response was dropped. `api.ts` is the only
> thing that refreshes and is the place to enforce it. If flaky-network logouts show up, the
> fix is a `revoked_at` grace window — noted in `AuthService.refresh()`, not built.

**A recurring rule is a 1:1 IOU, not a group split.** `memberUserIds` is always exactly
`[debtorId, creditorId]` — order encodes direction, so no "who pays whom" field was needed.
Settling one creates a **real** settlement via the same `POST /settlements`, then
cross-references the id back onto the obligation. One settlement lifecycle, not two.

**Events publish through a transactional outbox, not a post-commit hook.** A producer can't
both commit its change and send its Kafka event atomically — publish after commit and a crash
in between loses the event; publish before and a rollback sends a phantom. The `outbox` module
closes the gap: `outbox.append(...)` writes the event to a local table in the _same_
transaction as the change, and `OutboxRelay` polls that table and relays to Kafka, deleting
each row once the broker acks. Delivery is at-least-once (a crash between ack and delete
re-sends), which is fine because every consumer is already idempotent. Poison rows — bad
payload, or `max-attempts` send failures — are dead-lettered (parked with `failed_at`, kept
for replay) so one bad row can't wedge the queue. Replicas stay off each other's rows with
`FOR UPDATE SKIP LOCKED`. Remaining ceiling is sub-second latency; swap the poller for
Debezium CDC if that ever matters.

**Kafka for cross-service events, direct calls for same-service work.** Recurring due/overdue
notifications never leave notification-service, so they're a method call — no topic, no
redelivery semantics for something already in the same transaction.

**Gateway routes, it doesn't authenticate.** One public port, explicit path-prefix routes,
CORS, and a Redis leaky bucket (20 req/s, 5 on `/auth`; over the limit is a 429, never a
queued request — queueing at the edge trades a fast rejection for held connections). JWT
validation stays in each service, so bypassing the gateway gains nothing.

**Rate limits key on the user, not the IP.** IP is a bad bucket key in both directions: too
coarse (a NAT'd office shares one bucket) and too easy to escape (proxy pools are cheap, and
one IPv6 /64 hands a single machine 2^64 addresses). `UserKeyResolver` verifies the access
token's signature and keys on `sub`, so escaping your bucket means forging an HMAC. Anonymous
callers — i.e. `/auth/**` — fall back to IP, with IPv6 bucketed by /64.

**The limiter fails closed; Spring's does not.** `RedisRateLimiter` returns "allowed" when
Redis is unreachable, on the theory that traffic shouldn't depend on Redis. That's backwards
here: Redis down is exactly when an attacker wants the brakes off, and every admitted login
costs a BCrypt hash. `FailClosedRateLimiter` inverts it. The price is that Redis is now a
hard dependency of the edge and of login — the single node in compose is a SPOF for
authentication, and deserves a replica before this goes anywhere real.

**Credential stuffing is stopped per-account, not per-IP.** A stuffing run tries one password
against a million accounts from a million IPs; every IP sends one request, so no per-IP bucket
ever fills. `LoginThrottle` counts failures per account in Redis (hashed emails, TTL'd
counters — nothing durable) and escalates: 5 free attempts, then 30s doubling to a 15-minute
ceiling, cleared by a correct password. Escalating delay rather than hard lockout, because a
lockout hands anyone a griefing DoS — fail someone's login six times and they're locked out.
Unknown emails are counted too, or "no such user" becomes a free account-enumeration oracle.
`/auth/refresh` is deliberately exempt: failing login closed is a bounded annoyance, but
failing refresh closed would sign out every active user the moment Redis blipped.

**Discovery is Eureka; routes stay explicit.** Route URIs are `lb://auth-service` and
friends, so the load balancer picks a live instance from the registry. The gateway's
_discovery locator_ — which would auto-expose every registered service at `/SERVICE-NAME/**`
— stays **off**: a service must be in the route map to be publicly reachable, so registering
never publishes anything by accident. The registry is a single standalone node; clients serve
from their cached copy if it dies, so add a peer replica only when that stops being fine.

**No RBAC. Single-instance SSE.** No admin role, no `@PreAuthorize` anywhere.
`/notifications/stream` fans out from an in-memory emitter registry — correct for one
instance; scaling notification-service would need Redis pub/sub behind it. Not built.

## Contributing

Branch, commit, PR. Follow the existing `api/` / `service/` / `domain/` / `repo/` layout, and
add tests for new logic in the money and state-machine cores — `SplitCalculator`,
`DebtSimplifier`, `SettlementStateMachine`, `RecurrenceCalculator` all have suites already.
`mvn test` runs everything.

> **Anything touching transactions, revocation, or persistence must be tested against a real
> database, not Mockito.** A mock verifies a call was _made_, never that it _committed_ —
> which is exactly how refresh-token family revocation shipped as a silent no-op: the
> revoking UPDATE joined the caller's transaction and was rolled back by the 401 thrown right
> after, and every mocked test still passed.

---

<div align="center">

Split it evenly. Settle it for real.

</div>
