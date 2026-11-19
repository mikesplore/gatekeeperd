# AGENTS.md

## Project purpose

Gatekeeperd is a Kotlin/Ktor payment-gating and host control-plane backend for client applications on a VPS. A reverse proxy (nginx `auth_request` or Traefik ForwardAuth) calls Gatekeeperd before forwarding traffic. Active projects/services are allowed; blocked or overdue ones receive a payment-required response/paywall. Paystack and M-Pesa confirm payments; webhooks/callbacks restore access.

The backend is paired with the separate `gatekeeperd-frontend` React admin dashboard. This repository contains the API, gating engine, persistence, payment providers, Docker/nginx host ops, deployments, RBAC, and background workers.

The companion Scribed document and notification service is at `/home/mike/Development/scribed`. Gatekeeperd uses Scribed for invoices, receipts, and payment/suspension notifications.

## Repository map

- `src/main/kotlin/com/gatekeeper/Application.kt` — entry point (`serve`/`migrate`/`health-check`/`backfill`), plugin wiring, admin seeding, workers.
- `src/main/kotlin/com/gatekeeper/config` — typed configuration from environment variables (`AppSettings`, `AppEnvironment`).
- `src/main/kotlin/com/gatekeeper/plugins` — serialization, monitoring, JWT/CORS, DB/Redis, health, Prometheus `/metrics`, OpenAPI.
- `src/main/kotlin/com/gatekeeper/api` — shared errors/DTOs (uniform `{error, message, timestamp}`), `ActionResponse`, field-naming / deprecation helpers.
- `src/main/kotlin/com/gatekeeper/auth` — login, refresh, 2FA, password reset, profile.
- `src/main/kotlin/com/gatekeeper/rbac` — roles/permissions and fail-closed admin authorization.
- `src/main/kotlin/com/gatekeeper/admin` — JWT-protected project/service/ops/system routes and application services.
- `src/main/kotlin/com/gatekeeper/feature` — evolving domain slices (payment, project, service, nginx, customer, …).
- `src/main/kotlin/com/gatekeeper/gate` — public gate checks, paywall HTML/JSON, payment initiation helpers.
- `src/main/kotlin/com/gatekeeper/docker` — Docker Java API, wizard, cleanup.
- `src/main/kotlin/com/gatekeeper/deployment` — blue/green cutover workers and host deploy engine.
- `src/main/kotlin/com/gatekeeper/db/tables` — Exposed tables.
- `src/main/kotlin/com/gatekeeper/scheduler` / `core/worker` — auto-blocker, reconciliation, outbox-style workers.
- `src/main/resources/db/migration` — Flyway V1–V33.
- `docs/` — API, system guide, nginx, staging deployment.
- `/home/mike/Development/scribed` — companion service (not in this repo).

## Stack and conventions

- Kotlin 2.x, JVM 21, Ktor 3.x, Gradle Kotlin DSL, Koin DI.
- PostgreSQL via HikariCP + Exposed + Flyway (source of truth for billing, access, deploy, audit).
- Redis via Jedis for auth rate limits, refresh tokens, JWT revocation, customer sessions — **not** the authoritative gate-status cache.
- JWT HMAC256 access tokens (~15 minutes) + opaque refresh tokens (~30 days). Browser clients use HttpOnly cookie `gk_admin_refresh` (`Path=/api/auth`, SameSite=Strict); JSON `refreshToken` remains for compatibility. Admin routes use `auth-jwt` + RBAC.
- Payments: Paystack webhooks (HMAC) and M-Pesa Daraja callbacks.
- Docker via `DOCKER_SOCKET`. Outside `DEV`, `DOCKER_ALLOWED_REGISTRIES` and `DOCKER_ALLOWED_VOLUME_ROOTS` are required.
- JSON via kotlinx.serialization. Canonical wire names are camelCase. Legacy snake_case aliases remain on some gate/payment/invoice responses until Nov 2027; clients may send `Prefer: naming=camel` to omit them (see `docs/API.md` field-naming section).
- Validate input through `InputValidators`; return the uniform error envelope.
- Public gate routes are unauthenticated. Provider webhooks must verify signatures/tokens. OpenAPI/Swagger defaults off in `PROD` (`ENABLE_API_DOCS`).

## Important runtime behavior

- `GET /api/health` / `/api/health/live` — liveness.
- `GET /api/health/ready` — readiness (Postgres, Redis, migrations).
- `GET /metrics` — Prometheus text counters when `ENABLE_PROMETHEUS_METRICS=true` (default on).
- `GET /api/gate/auth` — nginx `auth_request` uses `200`/`403`.
- `GET /api/gate/check` — Traefik ForwardAuth uses `200`/`402` (JSON/HTML paywall).
- `GET /api/gate/paywall` — HTML paywall. Provider callbacks restore access after payment.
- `FAIL_MODE=open|closed` controls gate behavior when the **datastore** (Postgres) path fails; treat as an availability/security choice. Invalid values fail startup.
- Initial admin is seeded only when `users` is empty, from `ADMIN_EMAIL` / `ADMIN_PASSWORD` (password ≥ 8 chars).
- Auto-blocking uses due dates + `DEFAULT_GRACE_PERIOD_DAYS`.
- Docker/nginx may be unavailable locally; startup degrades where documented.
- Legacy Redis keys `project:status:{slug}` are cleanup-only; gate decisions are Postgres-authoritative.

## Environment and local development

1. Copy `.env.example` to `.env` with DB, Redis, JWT, and (when testing payments) provider values.
2. Run PostgreSQL and Redis locally or via your deployment stack.
3. Start with `./gradlew run` (default port `8080`).

Important variables include `DB_*`, `REDIS_*`, `JWT_*`, `ADMIN_*`, `PAYSTACK_*`, `MPESA_*`, `GATEKEEPER_PUBLIC_URL`, `CORS_ALLOWED_ORIGINS`, `DOCKER_*`, `FAIL_MODE`, `ENABLE_API_DOCS`, `ENABLE_PROMETHEUS_METRICS`. Never commit real secrets.

## Commands and verification

Prefer `rtk` as the shell-command prefix when available (`/home/mike/.codex/RTK.md`):

```bash
rtk ./gradlew test
rtk ./gradlew build
rtk ./gradlew run
```

CI runs `./gradlew --no-daemon test buildFatJar` on Java 21. Integration tests under `src/test/.../integration` use Testcontainers (Docker required). Run focused tests after Kotlin/API changes; run full test/build before handoff.

Paired frontend: `/home/mike/Development/gatekeeperd-frontend` (Node via NVM).

## Commit and push rules

- Commit completed changes unless the user asks not to.
- Before commit: run relevant tests (or state the skip), `git diff --check`, stage only requested files.
- Never push until the corresponding build succeeds for the exact changes being pushed.
- For cross-repo work, confirm both Gradle and frontend production builds before pushing either side.

## Documentation

- `docs/README.md` — product model index.
- `docs/API.md` — REST contract.
- `docs/backend-system-guide.md` — implementation/ops guide (migration history through V33).
- `docs/nginx-client-gating.md` / `docs/nginx-reverse-proxy.md` / `docs/staging-deployment.md`.
- Treat source, migrations, `docs/API.md`, and the system guide as authoritative over stale summaries.

## Change guidance

- Preserve unrelated user edits; avoid committing `.idea`/build outputs.
- Endpoint changes → update `docs/API.md` (+ OpenAPI when route inventory is affected).
- Config changes → update `.env.example` and docs.
- Be careful with payment, auth, Docker socket, nginx files, and DB migrations: add focused tests and explicit error handling.
- Do not use destructive git commands or leak secrets in logs/tests/docs.
