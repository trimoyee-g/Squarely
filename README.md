<div align="center">

# Squarely

**Split expenses, track recurring bills, and settle up with two-party acknowledgement —
a trusted shared record without exchanging payment screenshots.**

Split a bill any way you like — equal, exact, percentages, shares — and it becomes a running
ledger of who owes whom. Settling isn't one person clicking "paid": the payer claims it, the
receiver confirms or disputes it, and only then does the balance clear.

[![Java](https://img.shields.io/badge/Java-25-orange?style=flat-square&logo=openjdk)](https://openjdk.org/projects/jdk/25/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.2.1-green?style=flat-square&logo=springboot)](https://spring.io/projects/spring-boot)
[![Spring Cloud](https://img.shields.io/badge/Spring%20Cloud-2026.0.1-6DB33F?style=flat-square&logo=spring)](https://spring.io/projects/spring-cloud)
[![Redis](https://img.shields.io/badge/Redis-7-DC382D?style=flat-square&logo=redis&logoColor=white)](https://redis.io)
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

    auth["auth-service<br/>JWT · BCrypt · refresh"]
    expenses["expenses-service<br/>groups · expenses · balances<br/>settlements · recurring bills"]
    notif["notification-service<br/>notifications"]

    redis[("Redis 7<br/>event stream · rate limits · login throttle")]
    pg[("PostgreSQL 16<br/>one instance · 3 DBs, one login each<br/>auth · expenses · notify")]

    spa --> gw
    gw --> auth & expenses & notif
    auth & expenses & notif --> pg
    expenses -- "username lookup" --> auth

    expenses -- "expense.added<br/>payment.claimed / acknowledged / disputed<br/>bill.reminder" --> redis
    redis -- "event stream" --> notif
    gw -. "rate limits" .-> redis
    auth -. "login throttle" .-> redis
```

One shared module, not deployable: `common` (JWT issue/validate, resource-server security
config, event contracts, global exception handler). Redis holds the event stream, the gateway's
rate limiter buckets and auth-service's failed-login throttle. Money and membership are only
ever in Postgres.

## Getting Started

**Prerequisites:** Docker + Compose. For local dev outside containers: JDK 25, Maven 3.9+, Node 18+.

**1. Configure secrets.** Copy the template and fill in every value:

```bash
cp .env.example .env
# SECURITY_JWT_SECRET must be >= 256 bits (32+ chars):
openssl rand -base64 48   # paste into SECURITY_JWT_SECRET
# and set each *_PASSWORD to its own value; every service has its own database login
```

**2. Bring up the whole stack** — infra (Postgres, Redis), the gateway, and the three business services:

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
`SPRING_DATASOURCE_URL` / `SPRING_DATASOURCE_PASSWORD` / `SPRING_DATA_REDIS_HOST` env vars (Postgres is
`localhost:5432`, Redis `localhost:6379`; both are only published on your own machine). The gateway
and expenses find other services through `AUTH_SERVICE_URL`, `EXPENSES_SERVICE_URL` and
`NOTIFICATION_SERVICE_URL`.

## Services

| Service                  | Host port              | Owns                                                      | Responsibility                                                                                                                                                           |
| ------------------------ | ---------------------- | --------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| **gateway-service**      | 8080                   | stateless                                                 | Single public entrypoint: path-prefix routes, CORS, Redis leaky-bucket rate limit keyed on the JWT subject (IP only for anonymous callers), fail-closed                  |
| **auth-service**         | internal               | `users`, `refresh_tokens`                                 | Signup/login, JWT issuance, rotating refresh tokens with family reuse-detection, per-account failed-login throttle, batch id → display-name lookup |
| **expenses-service**     | internal               | `groups`, `group_members`, `expenses`, `expense_splits`, `ledger_entries`, `settlements`, `recurring_rules`, `payment_obligations` | Groups, membership, split calculation (equal/exact/percent/shares), append-only ledger, balances, debt simplification, settlement state machine, recurring bills and their daily job, idempotency, optimistic locking |
| **notification-service** | internal               | `notifications` | Event stream consumer, in-app notifications                                                                                                          |

Clients go through the gateway on `:8080`; the services have no host ports. Every service still
validates its own JWT, so the gateway is **not** a trust boundary: it routes, throttles, and
terminates CORS.

## Tech Stack

**Backend** — Java 25 · Spring Boot 4.2.1 · Spring Cloud 2026.0.1 (Gateway +
OpenFeign) · Spring Security with JJWT (symmetric HMAC; the secret's length picks
HS256/384/512) · Spring Data JPA · Flyway (`ddl-auto: validate` — Flyway owns the schema) ·
Redis 7 · PostgreSQL 16 · Maven multi-module · Lombok.

**Frontend** — React 18 · TypeScript 5.6 · Vite 5 · Tailwind (dark only) · React Router v6 ·
TanStack Query v5 · Three.js on the landing page, lazy-loaded so the ~470 kB never ships to
the authenticated app · a hand-rolled `fetch` wrapper that refreshes the access token on 401.
No global state library, no design system — shared primitives in `ui.tsx` cover every page.

## Event Stream

One Redis stream, `events`. Each entry is a type and a JSON payload; the contracts live in
`common`'s `Events`.

| Type                   | Producer | Consumer     | Purpose                                                          |
| ---------------------- | -------- | ------------ | ---------------------------------------------------------------- |
| `expense.added`        | expenses | notification | Participants notified                                            |
| `payment.claimed`      | expenses | notification | Payer says "I've paid" → receiver asked to confirm               |
| `payment.acknowledged` | expenses | notification | Receiver confirms → ledger entry written in the same transaction |
| `payment.disputed`     | expenses | notification | Receiver rejects the claim → payer notified                      |
| `bill.reminder`        | expenses | notification | Recurring bill upcoming, due or overdue → both people reminded   |

Expenses publishes after its transaction commits. Once the stream holds about 10,000 entries, new
events wait in the outbox until notification catches up and removes the ones it has handled.
Notification polls every second through a consumer group. A failed event is retried after 30
seconds, up to 5 attempts, then logged and dropped.

## Project Structure

```
Squarely/
├── pom.xml                  # Maven parent — aggregates common and the 4 services
├── docker-compose.yml       # Full stack: infra + gateway + services
├── common/                  # Shared lib: events/ security/ web/ — not deployable
├── gateway-service/         # :8080 — routes live in application.yml
├── auth-service/            # api/ domain/ repo/ service/ + Flyway migrations
├── expenses-service/        # group/ (split/ SplitCalculator), ledger/ (debt/, settlement/), recurring/, events/ (outbox)
├── notification-service/    # events/ (stream consumer), api/ service/
├── infra/                   # Dockerfile (parametrized by SERVICE), init-multi-db.sh
└── frontend/                # React SPA — api.ts, auth.tsx, ui.tsx, pages/
```

## Key Design Decisions

**Nothing materialised, everything derived.** Balances are computed from the append-only
`ledger_entries` on every read. Corrections are reversal rows, never edits — the ledger stays
a true audit trail.

**An expense and its debts are one transaction.** `addExpense` writes the expense and its
ledger entries together, so balances are correct the moment the request returns and one can't
exist without the other. The event stream only carries the notification.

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

**A recurring rule is a 1:1 IOU, not a group split.** It has one debtor and one creditor. Each
generated bill copies both, so editing or deleting the rule never changes who owes an existing
bill.

**Settling a bill is one call and one transaction.** `POST /obligations/{id}/settle` records the
debt, opens a normal settlement for it and links the two. The bill row is locked while that
happens, so a double click gets the same settlement back. From there it is the usual
claim → acknowledge handshake: one settlement lifecycle, not two.

**The daily bill job runs on one copy.** Each run first takes a Postgres advisory lock and skips
if another copy holds it. Reruns are harmless: a bill is unique per rule and due date, and a
reminder is only sent when a bill changes status.

**An event is saved with the change it describes.** Expenses writes events to an `outbox` table in
the same transaction as the expense or settlement, so a rollback never sends one and a crash never
loses one. `OutboxRelay` polls every second, adds them to the Redis stream and deletes each row
once Redis accepts it. If Redis is down or the stream is full, they wait. Copies of the service can relay side by side,
because `FOR UPDATE SKIP LOCKED` keeps them off each other's rows.

**Trouble in auth-service stays there.** Adding a member is the one call expenses makes to another
service. It times out after 2 seconds, at most 20 can wait at once, and after repeated failures a
circuit breaker stops calling for 10 seconds. Callers get a 503 straight away, and everything else
in expenses keeps working.

**The guarantee ends at Redis.** The outbox covers everything up to the stream, not the stream
itself. An event can still be lost if Redis loses its data before notification-service reads it,
or after five failed attempts to handle it. That's acceptable for notifications, not for money, which never goes
through the stream.

**Sending twice can't notify twice.** A crash after Redis accepts an event but before its row is
deleted sends it again. The event ID is created with the outbox row and travels with the event, and
`(event_id, user_id)` is UNIQUE on `notifications`, so handling a repeat is a no-op.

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

**Docker DNS is the service registry.** Services call each other by container name, so there is
no registry to run, and no window after a deploy where a healthy service isn't known yet. Each
container has a health check, and the gateway starts only once the services behind it are ready.
Routes are explicit: a service must be in the gateway's route map to be publicly reachable.

**No RBAC.** No admin role, no `@PreAuthorize` anywhere.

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
