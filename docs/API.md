# Gatekeeperd — API Documentation

API timestamps use ISO-8601 values with an explicit UTC offset. Database timestamps are returned in East Africa Time (`+03:00`).

Base URL: `http://localhost:8080` (development)  
Content-Type: `application/json` unless noted otherwise

Interactive API reference: [`/swagger`](http://localhost:8080/swagger) (when enabled)

OpenAPI 3.0.3 document: [`/openapi.yaml`](http://localhost:8080/openapi.yaml)

JSON OpenAPI document: [`/openapi.json`](http://localhost:8080/openapi.json)

OpenAPI/Swagger are enabled by default in `DEV` and disabled by default in `PROD`.
Set `ENABLE_API_DOCS=true` to expose them outside development. When disabled, those
paths return `404`.

The OpenAPI document lists all route operations declared by the backend, including
public, authentication, project, service, deployment, container, nginx, payment,
operations, and webhook routes. Some request and response schemas remain generic;
this guide and the linked Kotlin route source describe operation-specific fields and
behavior in detail.

---

## API design conventions

### Domains

| Prefix | Audience | Purpose |
| --- | --- | --- |
| `/api/health`, `/api/health/*`, `/metrics` | Ops / probes | Liveness, readiness, Prometheus scrape |
| `/api/auth/*` | Admin SPA | Login, refresh, 2FA, profile |
| `/api/gate/*` | nginx / Traefik | Access decisions and paywall bodies |
| `/api/admin/*` | Admin SPA | Projects, services, deploy, Docker, nginx, payments, RBAC |
| `/api/customer/*`, `/support/*` | Customer portal | Self-service access and billing |
| `/api/paystack/*`, `/api/mpesa/*` | Providers | Signed webhooks / callbacks |

Admin routes are JWT + RBAC. Gate and provider webhooks are unauthenticated but constrained by network placement and signature verification.

### Resources vs actions

- **Resources** return the entity (or a page of entities): projects, payments, containers, nginx sites.
- **Actions** mutate or validate without a natural new resource. Prefer `{ "ok": true, "message": "...", "data": {…} }` (`ActionResponse`) when the outcome is procedural. When an action creates a fetchable resource (payment link, deployment), return that resource shape instead of message-only JSON.
- List endpoints use `limit` / `offset` (or documented cursors) and include `total` / `hasMore` when paging.

### Errors

All JSON failures use a uniform envelope:

```json
{ "error": "code_snake", "message": "Human-readable explanation.", "timestamp": "2026-07-28T12:00:00+03:00" }
```

Optional `data` carries structured details (for example nginx conflict lists). Do not return bare strings for admin or gate JSON errors.

Malformed JSON and content transformation failures return a generic `400` message
(`The request could not be parsed` or `The request body could not be parsed`). Parser
details are logged server-side and are not returned to clients. Unmatched routes return
`404` with `No route matches this request`; the response does not echo the requested
path.

### Conventions for client authors

- **Contract sources.** `src/main/resources/openapi/openapi.yaml` is authoritative for request and response schemas, error responses and required permissions (`x-permissions`). `openapi.json` is generated from it. This guide explains behavior the schema cannot.
- **Timestamps** are ISO-8601 with an explicit offset, normally `+03:00` (`Africa/Nairobi`), for example `2026-07-28T12:00:00+03:00`. Dates (`dueDate`) are `YYYY-MM-DD`. Request timestamps that accept a local time (cash `paidAt`) are documented where used.
- **Money** is a JSON number on admin DTOs and a decimal string on invoice endpoints; every money field has a `currency` beside it.
- **Paging.** Paged responses carry `limit`, `offset`, `total` where the total is known, and `hasMore` where the endpoint documents it. Collection keys differ per endpoint (`projects`, `payments`, `entries`, `items`, `containers`, `sites`). Endpoints documented as returning a bare array are not paged.
- **Auth failures.** `401 unauthorized` means the access token is missing, invalid or expired; refresh once and retry. `403 insufficient_permissions` means the role lacks a permission; it carries no refresh hint. `503 revocation_check_unavailable` means token revocation could not be checked.
- **Rate limits** return `429` and, where noted, a `Retry-After` header holding integer seconds.

### Field naming and deprecation

Canonical JSON field names are **camelCase** (aligned with admin DTOs and the SPA).

Some gate/paywall and older payment/invoice responses still emit **legacy snake_case aliases** with the same values. Those aliases are deprecated:

- Default responses may include both camelCase and snake_case until **`Fri, 19 Nov 2027 00:00:00 GMT`**.
- Send `Prefer: naming=camel` to receive camelCase only (aliases omitted).
- Send `Prefer: naming=legacy` to force dual naming.
- Responses that still include aliases set `Deprecation: true`, `Sunset: Fri, 19 Nov 2027 00:00:00 GMT`, and a `Link` relation pointing here.

New endpoints must not introduce snake_case wire fields. After the sunset date, aliases will be removed without a further compatibility window.

### Versioning

The HTTP API is unversioned in the path (`/api/...`). Breaking changes require either a compatibility period with dual fields/headers (as above) or an explicit new path/media type. Additive fields are always allowed. Treat OpenAPI + this guide as the contract; regenerate OpenAPI when route inventory changes.

---

## Authentication

### POST /api/auth/login
Get a JWT access token for admin endpoints and set a refresh cookie, or start a two-factor challenge.

**Request:**
```json
{
  "email": "admin@gatekeeper.local",
  "password": "admin123"
}
```

**Response (no two-factor):**
```json
{
  "token": "eyJhbGciOiJIUzI1NiJ9...",
  "refreshToken": "opaque-refresh-token",
  "requiresTwoFactor": false,
  "challengeToken": null
}
```

**Response (account has TOTP enabled):** no tokens are issued and no cookie is set.
```json
{
  "token": "",
  "refreshToken": "",
  "requiresTwoFactor": true,
  "challengeToken": "opaque-challenge-token"
}
```
`challengeToken` is valid for 5 minutes. Send it to `POST /api/auth/2fa/verify`. Clients must branch on `requiresTwoFactor`, not on empty strings.

Also sets HttpOnly cookie `gk_admin_refresh` (`Path=/api/auth`, `SameSite=Strict`, `Secure` in PROD, 30-day TTL) when tokens are issued.

**Errors:**

| Status | `error` | Meaning |
| --- | --- | --- |
| 400 | `invalid_request` | Body unparsable, email or password missing, or email malformed. |
| 400 | `invalid_credentials` | Unknown email or wrong password. Deliberately not `401`, so a login failure is never mistaken for an expired session. |
| 403 | `user_suspended` | Password was correct but the account is inactive. |
| 429 | `login_rate_limited` | More than 10 attempts per email or per client IP in 15 minutes. `Retry-After` is integer seconds (`900`, the window length). |
| 503 | `redis_unavailable` | Rate-limit or refresh-token storage is down; retry later. Also returned by refresh. |

A successful login clears the per-email attempt counter.

**Notes:**
- On first startup, if no users exist, an admin is created from `ADMIN_EMAIL` and `ADMIN_PASSWORD` in `.env`.
- If those env vars are missing on a fresh database, no admin user is created and login will fail until you set them and restart.
- Access token expires in 15 minutes. Prefer keeping it in memory only; refresh via cookie.
- `refreshToken` remains in the JSON body for compatibility; browser clients should rely on the cookie. Native clients must store it securely and send it in the refresh body.
- Include the access token in `Authorization: Bearer <token>` for protected routes.

### POST /api/auth/2fa/verify
Completes a two-factor sign-in. Public (no JWT).

**Request:** `{ "challengeToken": "...", "code": "123456" }`. `code` is a TOTP code or an unused recovery code (a recovery code is consumed when accepted).

**Response:** identical to a successful login: `{ "token", "refreshToken", "requiresTwoFactor": false, "challengeToken": null }`, and the refresh cookie is set. The challenge token is single use once it succeeds; after a wrong code it stays valid until its 5-minute expiry so the user can retry.

**Errors:** `401 invalid_two_factor_challenge` (missing, unknown or expired challenge), `401 invalid_two_factor_code` (wrong code), `429 two_factor_locked` (5 failed codes lock the account's two-factor sign-in for 15 minutes; no `Retry-After` header is sent).

### POST /api/auth/refresh
Rotate the refresh credential and issue a new access JWT.

Accepts either:
- JSON `{ "refreshToken": "..." }`, or
- the `gk_admin_refresh` cookie (credentialed request). Cookie-only refresh requires `Origin`/`Referer` to match `CORS_ALLOWED_ORIGINS`.

**Response:** same shape as login (`token`, `refreshToken`, `requiresTwoFactor: false`, `challengeToken: null`). The presented refresh token is invalidated; always persist the new one. The HttpOnly cookie is refreshed too.

**Errors:** `401 invalid_refresh_token` (missing, unknown, expired or already rotated), `403 invalid_refresh_origin`, `503 redis_unavailable`.

### POST /api/auth/revoke-refresh
Deletes the refresh token (body and/or cookie) and clears `gk_admin_refresh`. Idempotent: always `200 { "status": "refresh_revoked" }`, even for an unknown token.

### GET /api/auth/me
Get the authenticated admin user's profile and effective permissions (JWT required).

**Response:**
```json
{
  "email": "admin@gatekeeper.local",
  "role": "admin",
  "displayName": "Admin",
  "avatarUrl": "https://www.gravatar.com/avatar/...",
  "totpEnabled": true,
  "createdAt": "2026-07-28T12:00:00+03:00",
  "permissions": ["projects.read", "projects.manage", "payments.read"]
}
```

- `permissions` is the complete list of permission codes (`resource.action`) the current role grants. Roles flagged super-admin (the built-in `admin` role) receive every code in the catalog, so clients can rely on this list alone and do not need to special-case `admin`. The list is empty when the account or its role is inactive. Fetch it again after sign-in and after a refresh; role changes apply at once on the server.
- `displayName` and `avatarUrl` may be empty or absent; `totpEnabled` always is present.
- Errors: `401 unauthorized`, `404 user_not_found`.

---

## Public Endpoints (No Auth)

### GET /api/health
Health check.

**Response:**
```json
{
  "status": "ok"
}
```

### GET /api/health/live
Process liveness check. Returns `200 OK` when the application process is running.

### GET /api/version
Public, read-only deployment version check. It compares the commit running on this host with the latest successful `build.yml` commit recorded by the automatic deployment checker. The result is based on a local snapshot, so this endpoint does not contact GitHub.

Example response:
```json
{
  "status": "up_to_date",
  "runningCommit": "0123456789abcdef0123456789abcdef01234567",
  "latestSuccessfulCommit": "0123456789abcdef0123456789abcdef01234567",
  "checkedAt": "2026-10-14T11:00:00Z",
  "upToDate": true,
  "deploymentHoldReason": null
}
```

### GET /api/admin/system/deployment-diagnostics
Returns metadata for the latest host deployment attempt. If that attempt failed, the response includes the last 64 KiB of its combined deployment output with common credential patterns redacted. Requires the `logs.read` permission. The endpoint reads only the deployment attempt directory; it does not expose arbitrary host files.

The deployer stores one `.meta` file and one `.log` file per attempt under `/opt/gatekeeperd/deployment-attempts`. Log files are readable by the Gatekeeperd service account and attempts older than 90 days are removed on the next deployment attempt.

### POST /api/admin/system/deploy
Start an immediate check for and deployment of the latest successful Gatekeeperd build (JWT required).

The endpoint starts the same root-owned systemd service used by the five-minute automatic
deployment timer and returns immediately; it does not wait for the JAR replacement or service
restart. Query `GET /api/version` again after the deployment completes to verify the result.

**Response:**
```json
{
  "started": true,
  "message": "Deployment check started; refresh deployment status shortly."
}
```

`status` is `up_to_date`, `update_available`, `deployment_failed`, `check_stale`, or `unknown`. Commit values are nullable if marker files are missing or invalid. `check_stale` means the last GitHub check is older than 15 minutes; `unknown` means required metadata has not been recorded. `deploymentHoldReason` is `deployment_failed` when the latest build's rollout failed, `rolled_back` when that revision was held after rollback, or null otherwise. The latest successful commit identifies the held revision. This endpoint reveals commit identifiers and deployment status, but no secrets or workflow artifacts.

### GET /api/health/ready
Dependency readiness check. Returns `200 OK` only when PostgreSQL and Redis are reachable; otherwise returns `503 Service Unavailable` with dependency booleans.

### GET /api/gate/check?project={slug}[&domain={domain}]
Gate check endpoint called by Traefik ForwardAuth. Never expose this to the public internet directly.

When `domain` is supplied, Gatekeeperd resolves the configured site by domain, then its service and project access state. This determines service-scoped blocking and the reason source. Calls that omit `domain` continue to resolve by project/site slug.

**Responses:**
- `200 OK` — project is active, Traefik forwards the request to the client container
- `402 Payment Required` — project is blocked
  - For `frontend` projects: `Content-Type: text/html`, body is a paywall page
  - For `backend` projects: `Content-Type: application/json`, body uses camelCase. Legacy snake_case aliases are included by default until the sunset date; send `Prefer: naming=camel` to omit them (see [Field naming and deprecation](#field-naming-and-deprecation)):
    ```json
    {
      "error": "payment_required",
      "message": "Access is temporarily paused.",
      "timestamp": "2026-07-28T12:00:00+03:00",
      "paymentLink": "/api/customer/projects/demo/portal",
      "payUrl": "/api/customer/projects/demo/portal",
      "amountDue": "50.00",
      "blockReason": "manual_hold",
      "reasonSource": "service",
      "reasonNote": "Maintenance requested by the customer",
      "service": "frontend",
      "contact": "support@gatekeeper.local",
      "payment_link": "/api/customer/projects/demo/portal",
      "pay_url": "/api/customer/projects/demo/portal",
      "amount_due": "50.00",
      "block_reason": "manual_hold",
      "reason_source": "service",
      "reason_note": "Maintenance requested by the customer"
    }
    ```
- `402` with JSON for unrecognized slugs (fail-closed):
  ```json
  {
    "error": "unknown_project",
    "message": "The requested project is not recognized.",
    "timestamp": "2026-07-28T12:00:00+03:00"
  }
  ```

**Notes:**
- This endpoint must NOT be internet-reachable. Only Traefik on the internal Docker network should call it.
- Gate authorization reads the current project/service state from PostgreSQL for each request; Redis status entries are not trusted for access decisions. Legacy gate-cache entries are deleted after state changes.
- Dual-named JSON responses include `Deprecation` / `Sunset` headers while aliases remain.

### GET /api/gate/auth?project={slug}[&domain={domain}]
Lightweight gate check for **nginx `auth_request` only**. Returns empty body. The `project` parameter may be a project slug for its default service or a site slug for a service-specific site. Project billing blocks apply to every service; service access blocks apply only to that site's service.

**Responses:**
- `200 OK` — effective access is active; nginx should proxy to the client app
- `403 Forbidden` — effective access is blocked or unknown; pair with `error_page 403 = @paywall` and serve `/api/gate/check` from a named location for the paywall body

**Why this exists:** nginx `auth_request` treats `402` as an internal error and returns **500** to the client. Only `401` and `403` are valid deny codes for the auth subrequest. Use `/api/gate/auth` for the subrequest and `/api/gate/check` for the paywall response.

See `docs/nginx-client-gating.md` for a full nginx example.

### GET /api/gate/paywall?project={slug}[&domain={domain}]
Reason-specific HTML block page for blocked clients. The site's domain resolves to its service. A project block applies to every service and takes precedence when choosing the reason and note; a service-only block applies only to that service. Payment blocks show the balance and direct the customer to sign in to the customer portal to choose a payment method and pay. Other reasons show their reason and support contact.

**Response:** `402 Payment Required`, `Content-Type: text/html`

### GET /api/gate/pay?serviceId={uuid}[&project={slug}][&amount={amount}]
Public service-scoped Paystack initiation. `serviceId` is required; `project` is optional and, when omitted, Gatekeeperd resolves the owning project from the service. The balance is read from that service’s linked invoice; the default is its full available balance. A requested amount must be greater than zero and no more than the available balance after pending payments. Customer payment choices are presented in the signed-in portal; the public paywall links there instead of initiating checkout.

**Response:** `302` redirect to Paystack, or `4xx/5xx` JSON error if Paystack is not configured.

**Requires:** billing email and payment provider configuration. Project-wide checkout is rejected for public multi-service projects unless a service is selected.

### GET /api/gate/payment/callback?project={slug}&reference={ref}
Paystack browser return URL after payment. Redirects the browser to the project domain. The handler accepts Paystack's `reference` query parameter and its `trxref` alias; when `reference` is absent, it uses `trxref`. Project activation is handled by the signed Paystack webhook. A generic `route_not_found` 404 means the request did not reach a backend build with this route registered; `project_not_found` or a payment verification error means route matching succeeded.

**Note:** current public checkout requires a service scope and settles that service's invoice; it does not clear a project-wide block. Project-level access blocks remain global overrides and must be cleared through the project administration workflow. Legacy project-scoped payments without a service scope are not accepted as successful billing events.

### Gatekeeperd Support

Gatekeeperd serves the customer support and billing experience directly. Route the support hostname to the Gatekeeperd backend. `GET /` and `GET /support` render the public help page; after email verification, `/support/services` shows only projects and services assigned to that customer.

The React customer portal is served from the configured customer frontend URL and uses the same email-code customer session. It provides a cross-service invoice and payment view. Its account endpoint scopes all records from the session; callers must not supply a customer ID.

`POST /support/access/request` accepts an `application/x-www-form-urlencoded` `email` field. The response is intentionally the same whether or not the email belongs to a customer. Matching accounts receive a six-digit code that expires after five minutes. A code is limited to five verification attempts, and requests are limited to three per email per 15 minutes. A successful code creates an opaque, HttpOnly, SameSite=Strict session cookie for eight hours; production cookies are Secure. Redis must be available for this flow.

The support page shows access suspension separately from a live HTTP check against the configured service upstream. The connection check requests `/` and considers HTTP 200–499 responsive; this is an availability signal, not a full website test. Missing upstream configuration is shown as unknown.

`POST /support/logout` revokes the support session. Customer status, account, invoice, receipt, reminder, and support APIs require this session. Project and service records are resolved from that verified customer, and cross-customer records return not-found.

#### POST /api/customer/access/request
Accepts JSON `{ "email": "customer@example.com" }` and returns a generic message with an opaque challenge. It does not reveal whether the email is registered.

#### POST /api/customer/access/verify
Accepts JSON `{ "challenge": "...", "code": "123456" }`. A valid code sets the same HttpOnly customer session cookie used by the support flow.

#### GET /api/customer/account
Requires the customer session cookie. Returns only the signed-in customer's services, invoice totals, paid amounts, balances, due dates, available payment methods for each service, payment history, and receipt links. The response is private and must not be cached.

#### GET /api/customer/services/{serviceId}/invoice
Requires the customer session cookie and returns an invoice PDF only if the service is linked to that customer.

#### POST /api/customer/access/logout
Revokes the current customer session and clears the session cookie.

#### GET /api/customer/projects/{slug}/status
Requires the Gatekeeperd Support session cookie. Returns that customer's access status, amount due, due date, payment history, receipt URLs, payment URL, portal URL, and support URL.

#### GET /api/customer/projects/{slug}/payments/{paymentId}/receipt
Requires the Gatekeeperd Support session cookie and verifies project ownership. For a successful payment, Gatekeeper asks Scribed to issue or idempotently return the persisted PDF receipt.

#### GET /api/customer/projects/{slug}/portal
Redirects to `${GATEKEEPER_FRONTEND_URL}/portal/{slug}`.

#### GET /api/customer/projects/{slug}/payment-success?reference={ref}
Redirects to `${GATEKEEPER_FRONTEND_URL}/payment/success` with project and reference query parameters.

#### GET /api/customer/projects/{slug}/reminder
Requires the Gatekeeperd Support session cookie and verifies project ownership. Returns an email-ready reminder payload containing the recipient, subject, message, and payment URL.

#### POST /api/customer/projects/{slug}/support
Creates a persisted support request. Body:
```json
{"name":"Jane Doe","email":"jane@example.com","message":"I need help restoring access."}
```

---

## Admin Endpoints (JWT Required)

All endpoints below require `Authorization: Bearer <token>` header and the permission required for that operation. Permissions are evaluated against the user's current active role on each request. Unknown `/api/admin/*` routes are denied by default. The built-in `admin` role is an immutable superuser; other roles receive only their explicitly assigned permissions.

### Role-based access control

Roles are assigned to admin accounts through the user-management endpoints. The built-in `operator` and `viewer` roles are editable starting points. Custom role keys must start with a lowercase letter and contain 2–64 lowercase letters, digits, hyphens, or underscores. The administrator role cannot be modified or deleted, and a role assigned to a user cannot be deleted. To remove access from a role, deactivate it; its users are denied protected requests immediately.

#### GET /api/admin/rbac/permissions
List the permission catalog. Requires `roles.read`.

#### GET /api/admin/rbac/roles
List roles and their permission grants. Requires `roles.read`.

#### POST /api/admin/rbac/roles
Create a role. Requires `roles.manage`.

```json
{
  "key": "billing_operator",
  "displayName": "Billing Operator",
  "description": "Can review and record payments.",
  "permissions": ["payments.read", "payments.manage"]
}
```

#### GET /api/admin/rbac/roles/{key}
Get one role. Requires `roles.read`.

#### PUT /api/admin/rbac/roles/{key}
Replace the role's display name, description, active state, and full permission set. Requires `roles.manage`.

```json
{
  "displayName": "Billing Operator",
  "description": "Can review payments.",
  "active": true,
  "permissions": ["payments.read"]
}
```

#### DELETE /api/admin/rbac/roles/{key}
Delete an unassigned custom role. Requires `roles.manage`.

Permission codes follow `<resource>.<action>`; available resources are `roles`, `users`, `projects`, `customers`, `services`, `deployments`, `payments`, `nginx`, `docker`, `integrations`, `logs`, `audit`, `notifications`, `operations`, and `system`. The administrator may assign only permissions they already hold unless they are the built-in superuser. User creation and role changes enforce the same rule to prevent privilege escalation. Raw container creation/deletion, network changes, volume changes, image pulls, and pruning require both `docker.manage` and `system.manage`; routine container start/stop/restart require `docker.manage`. Mutating raw Docker operations are written to the audit log without environment values or credentials.

Some combined operations require multiple permissions. For example, project setup deployments require both `projects.manage` and `deployments.manage`; configuring a domain gateway requires project and nginx permissions.

#### GET /api/admin/search?q={query}
Searches customers, projects, services, and domain records. Requires `projects.read`; each result category is included only when the user also has its corresponding read permission. Domain results include service bindings, project domains, active Nginx sites, and managed or manual Nginx configs so stale ownership can be located.

### GET /api/admin/projects
List projects with their status, client info, and due dates. Returns a page object (requires `projects.read`).

**Query parameters (all optional):**
- `search` — case-insensitive match on name, slug, domain or customer name.
- `status` — exact match: `active`, `blocked` (automatic overdue block) or `manual_block` (administrator block). To show every blocked project request both values. Overdue-but-not-yet-blocked projects are listed by `GET /api/admin/projects/overdue`.
- `limit` — 1–500, default `500`.
- `offset` — default `0`.

**Response:**
```json
{
  "projects": [
    {
      "id": "uuid",
      "slug": "acme-corp",
      "name": "Acme Corp",
      "domain": "acme.com",
      "status": "active",
      "blockReason": null,
      "deploymentMode": "developer_hosted",
      "serviceMode": "development",
      "lifecycleStatus": "active",
      "clientName": "John Doe",
      "clientEmail": "john@acme.com",
      "paystackCustomerCode": "CUS_xxx",
      "amountDue": 5000.00,
      "currency": "KES",
      "dueDate": "2026-08-01",
      "gracePeriodDays": 3,
      "createdAt": "2026-07-28T12:00:00+03:00",
      "updatedAt": "2026-07-28T12:00:00+03:00"
    }
  ],
  "total": 1,
  "limit": 500,
  "offset": 0
}
```

`total` is the number of projects matching the filters, before paging.

### GET /api/admin/projects/{slug}
Get single project details + payment history + audit log.

Project responses include independent `deploymentMode`, `serviceMode`, `lifecycleStatus`, `status`, and `blockReason` fields. Use the dedicated transfer and archive operations for lifecycle changes.

**Response:**
```json
{
  "project": { /* project object as above */ },
  "payments": [
    {
      "id": "uuid",
      "projectId": "uuid",
      "paystackReference": "ref_xxx",
      "amount": 5000.00,
      "status": "success",
      "paidAt": "2026-07-28T12:00:00+03:00",
      "rawWebhookPayload": "...",
      "createdAt": "2026-07-28T11:00:00"
    }
  ],
  "auditLog": [
    {
      "id": "uuid",
      "projectId": "uuid",
      "action": "payment_received",
      "actor": "system",
      "reason": "payment_received via webhook",
      "createdAt": "2026-07-28T12:00:00+03:00"
    }
  ],
  "adjustments": []
}
```

`auditLog` is canonical. `audit_log` is a deprecated alias carrying the same entries (it is `null` with `Prefer: naming=camel`). `adjustments` lists billing adjustments (`id`, `projectId`, `type`, `amount`, `reason`, `actor`, `createdAt`).

### Project setup flow

Create projects with the setup API. `POST /api/admin/projects` was removed. Project creation only requires a name and an associated customer; domain, source/runtime, credentials, gateway, and deployment can be added later from the project overview.

#### POST /api/admin/project-setup/projects

Create a project without a Docker container or domain. Requires `name` and `customerId`; accepts optional `domain`, `amountDue`, `currency`, `dueDate`, and `gracePeriodDays`. Service type is configured on each service. Omit `domain` until the gateway is configured. The server generates the project slug from the name. If that slug is already in use, including by an archived project, it appends a random suffix; callers do not choose or edit the slug.

Returns `201 Created` with `{ "projectId": "<uuid>", "slug": "<slug>", "status": "created" }`.

#### GET /api/admin/project-setup/projects/{projectId}?serviceId={uuid}

Read setup progress for continuing optional service configuration. `serviceId` is optional and defaults to the project's default service. Returns project identity, that service's saved source/runtime configuration (environment keys and version references), desired gateway/site state, and both the active deployment pointer and latest deployment attempt status. It never returns registry passwords or application environment values.

#### GET /api/admin/project-setup/containers

List running Docker containers that can be considered for project adoption. The response includes container identity, image, network, published TCP port mappings, and only the number of environment variables; it never returns environment values.

#### POST /api/admin/project-setup/projects/{projectId}/adopt-container

Attach an already-running container as a canonical active deployment without restarting it. Accepts `{ "containerId": "<docker-id-or-name>", "containerPort": 8080, "serviceId": "<optional-service-uuid>" }`; omitted `serviceId` selects the project's default service. The selected TCP container port must be published and reachable on the host. The selected service's desired source/runtime configuration is updated to match the adopted container. Existing container environment values are captured into an encrypted service environment-set version and are never returned or copied into the deployment snapshot. If the service has a managed nginx site, its config is validated and switched before the deployment becomes active. Any previous runtime is left running. Returns `201 Created` with deployment ID, container name, and environment variable count.

#### PUT /api/admin/project-setup/projects/{projectId}/source-runtime

Create or update the desired configuration for a service/environment. Accepts optional `serviceId` (omitted selects `default`), an optional GitHub `repository` and `gitRef`, registry/image, optional `preset` (`postgres` or `redis`), `runtimeOptions`, `volumes`, optional `containerPort` primary port, optional legacy `hostPort`, network/restart policy, service-level `env`, optional pinned `sharedEnvironmentSetId` plus `sharedEnvironmentSetVersion`, `environment`, and readiness settings. The admin project setup flow uses the same container maker as standalone container creation; its preset, startup options, volumes, ports, network, restart policy, and environment are saved in the deployment configuration and execution snapshot. Choose one source: set `repository` to build from GitHub, or omit it to deploy the configured prebuilt Docker image. In GitHub mode, `imageName` and `imageTag` identify the build output artifact; they are not a second source. GitHub auto-deploy is only available when a repository is configured. For a prebuilt image, the worker checks the deployment host's local Docker daemon first and deploys that local image when present; it pulls from the configured registry only when the image is missing locally. A source build is built and pushed to its configured registry. Rollbacks use the recorded image digest when available. For a deployment-managed nginx site, the primary port is the configured `containerPort`; when omitted, the image must expose exactly one TCP port. Images exposing zero or multiple ports require an explicit primary port so nginx cutover is unambiguous. Other exposed TCP ports are also mapped and readiness-checked. If the image declares no TCP ports, the optional saved `containerPort` is used. Wizard-supplied HTTP/TCP probe targets do not override Docker's declared ports. Environment values are stored only in encrypted, immutable versions; responses expose key names and version references, never values. At deployment time, imported shared variables are loaded first and service values override matching keys. Managed deployments reserve stable host ports from `DEPLOYMENT_HOST_PORT_RANGE` (default `32000-40000`) and alternate between two persisted slots for blue/green cutovers; ports bind to `127.0.0.1`. `environment` defaults to `production`. This saves desired state only and is safe to repeat; it does not queue a deployment.

Returns `{ "configurationId": "<uuid>", "environment": "production", "status": "configured" }`.

#### PUT /api/admin/projects/{projectId}/environment/shared

Accepts `{ "environment": "production", "values": { "KEY": "value" } }` and creates a new encrypted project shared-environment version. Services pinned to the previous latest shared version are refreshed to the new version and each gets a deployment queued in the same transaction. Services pinned to older versions are left pinned. Returns `202 Accepted` with `{ "setId": "<uuid>", "version": 2, "deploymentIds": ["<uuid>"] }`. Values are write-only.

#### GET /api/admin/projects/{projectId}/environment/shared?environment={name}

Returns shared environment version metadata: latest version, IDs, version numbers, key names, creation timestamps, and actors. Values are never returned.

#### GET, POST /api/admin/projects/{projectId}/services

List project services or create one with `{ "name": "API", "serviceType": "backend" }`. Service types are `frontend`, `backend`, `worker`, `database`, `redis`, `cache`, and `custom`. Names may contain letters, digits, spaces, hyphens, underscores, and periods (1–63 characters); they must start and end with a letter or digit. Names are unique within a project; `default` is reserved case-insensitively. Responses include the service type, access status, and block reason.

#### GET, PATCH, DELETE /api/admin/projects/{projectId}/services/{serviceId}

Read, update, or delete a service. PATCH accepts `name`, `accessStatus` (`active`, `blocked`, or `manual_block`), and the compatibility `blockReason` text. Structured blocks accept `blockReasonCode` (`payment`, `manual_hold`, `abuse_tos`, `suspended_by_request`, or `other`) and optional `blockReasonNote`. Set `isDefault: true` to make this the project's default service; the previous default is cleared atomically. The current default cannot be unset directly. Responses include these reason fields and `isDefault`. Setting access to `active` clears the reason and note. The default service may be renamed but cannot be deleted; its identity and linked runtime data remain unchanged. Deleting another service removes its Nginx site configurations, site records, domain bindings, active service links, and deployment containers recorded exclusively for that service (after stopping them), releasing its domains. Containers also referenced by another service are preserved. Docker must be available when container cleanup is required; cleanup failures leave the service record for retry. Payment records/events, project audit logs, notifications, and deployment/environment history are retained; history rows are detached from the deleted service identity. The delete response lists released domains, removed containers, and retained record categories.

#### POST /api/admin/projects/{projectId}/services/{serviceId}/adjustments

Add a service-scoped charge or discount with `{ "type": "ADDITIONAL_CHARGE", "amount": 500.00, "reason": "Added reporting feature" }`. The service must already have a Gatekeeper service invoice; otherwise the API returns `409 service_invoice_required`. The adjustment is stored against that service, leaving sibling service and project-level balances unchanged. The operation writes a `service_adjustment` audit entry.

#### POST /api/admin/projects/{projectId}/services/{serviceId}/invoice

Create a Gatekeeper invoice for a service that does not already have one. Accepts `{ "description": "Hosting and maintenance", "amount": 2500.00 }`; the amount is entered for that service and does not use the project amount. The project currency and due date are applied, and invoice identity is linked to both the project and service. Returns `409 service_invoice_already_exists` if the service already has an invoice.

#### GET, PUT /api/admin/projects/{projectId}/services/{serviceId}/environment?environment={name}

GET returns `{ "effectiveValues": { "KEY": "value" } }` with the currently configured values, including values inherited from the pinned project-shared set, so the admin editor can prefill the form. This authenticated endpoint returns secrets to administrators; keep it protected. PUT accepts `{ "environment": "production", "values": { "KEY": "value" }, "replaceExisting": true }`. With `replaceExisting: true`, `values` is the complete desired environment and omitted keys are removed; otherwise submitted keys are merged with existing service keys. The server stores an encrypted deployment snapshot and queues deployment when a runtime configuration exists. Without a runtime configuration, it saves the environment for the next deployment. The response includes queued deployment IDs; internal environment snapshots are not shown in this editor.

#### GET /api/admin/projects/{projectId}/services/{serviceId}/active-deployment?environment={name}

Returns the active deployment's container name, image/commit metadata, and its shared/service environment version references. Each resolved environment key includes its source (`project_shared` or `service`) and an HMAC-SHA-256 fingerprint of the key/value pair. No active deployment returns `404 active_deployment_not_found`.

#### GET /api/admin/projects/{projectId}/services/{serviceId}/runtime?environment={name}

Returns the active runtime, or the latest ready candidate when no active deployment exists. The response includes its deployment `status`, container name, published port mappings (`containerPort` to `hostPort`), image/commit metadata, and shared/service environment version references. Port mappings come from the recorded deployment runtime so the UI can show them with the runtime response instead of making a later Docker lookup. A ready candidate has passed container readiness; it remains ready while an existing enabled managed Nginx site's upstream cutover is pending. If there is no enabled managed site, the deployment can become active without creating an Nginx config. Environment keys are represented only by their source and HMAC-SHA-256 fingerprint. No active or ready runtime returns `404 runtime_not_found`.

#### GET /api/admin/projects/{projectId}/services/{serviceId}/connection-details?environment={name}

For services typed `database` or `redis`, inspects the active runtime (or ready candidate) and returns recognized PostgreSQL/Redis database name, username, password, internal Docker address, and published host address when available. The Service deployments panel reveals these values on demand and supports copying the URLs. It does not return arbitrary environment variables. Requires deployment read permission.

#### GET /api/admin/projects/{projectId}/services/{serviceId}/domains

Lists the service's domain bindings, published container ports, and currently unbound ports. Domain bindings are managed independently from deployment configuration; before a deployment, a binding may remain pending.

#### POST /api/admin/projects/{projectId}/services/{serviceId}/domains

Creates a binding with `{ "domain": "app.example.com", "containerPort": 8080 }`. The port is optional for a single-port or not-yet-deployed service, but is required when the active runtime publishes multiple ports. Repeating the request for a domain already bound to this service returns the existing binding; if another service owns it, the conflict response identifies that service. Use global search to locate the current binding before reassigning the domain.

#### PUT /api/admin/projects/{projectId}/services/{serviceId}/domains/{bindingId}

Renames or repoints an existing binding. The same port validation and pending behavior as creation apply.

#### DELETE /api/admin/projects/{projectId}/services/{serviceId}/domains/{bindingId}

Removes a binding. Bindings only map hostnames to exposed container ports; there is no primary-domain concept.

#### PUT /api/admin/project-setup/projects/{projectId}/domain-gateway

Add a service domain binding. Accepts `domain`, optional `serviceId` (omitted selects `default`), and optional `containerPort`. A single published runtime port is attached automatically. When multiple container ports are published, `containerPort` is required. The response includes the binding list and its lifecycle status. Bindings remain pending before deployment and become `port_unavailable` if a later deployment drops their port. Enabling nginx remains a separate action.

#### POST /api/admin/project-setup/projects/{projectId}/deploy?serviceId={uuid}

Queue a deployment from the saved desired configuration and current commit on its configured Git ref. `serviceId` is optional and defaults to the project's default service. The deployment history trigger is `manual_latest_commit`. `serviceId` is a query parameter; this route has no request body. Returns `202 Accepted` with `{ "deploymentId": "<uuid>", "status": "queued" }`. Errors: `400 invalid_service_id`, `404 project_not_found` / `service_not_found`, `409 source_runtime_required` / `deployment_not_queued`.

### GET /api/admin/projects/{slug}/overview

Returns sectioned project state: `accessLifecycle`, `desiredConfiguration`, `currentDeployment`, `domainsGateway`, and `customerBilling`. `domainsGateway` includes service domain bindings and `unboundPorts`, computed from active deployment port mappings. The current runtime and upstream come from the canonical active deployment and Phase 3 resolver, not `projects.container_name`. `runtimeHealth` is inspected from the active deployment's persisted runtime container. `currentDeployment.portMappings` lists each published `containerPort`, assigned `hostPort`, and recorded `hostIp`; legacy deployments with only a primary port return that mapping when available. `currentDeployment.publicExposure` is true while an adopted active container has a published port bound to `0.0.0.0` or `::`; it becomes false when that deployment is retired. Secret and credential values are never included; only version references are returned.

### GET /api/admin/projects/{slug}/deployments/history

Returns canonical deployment history for a project as `{ "projectId", "environment", "items": [...] }` (not paged; newest first; optional `environment`, default `production`). Optional `serviceId` filters the list to one service owned by the project. Each item carries `routingRole` (`active`, `standby`, `pending`, `retired` or `inactive`, derived from `status`: `active` serves traffic, `standby` is a `ready` candidate that has not been cut over, `pending` is queued or being built/checked, `retired` is `superseded` or `rolled-back`, `inactive` is `failed` or `cancelled`), `cutoverState`, runtime details (`runtimeContainerName`, `runtimeHostPort`, `runtimePorts`, and live `runtimePresent`/`runtimeState`/`restartCount` when Docker is reachable) and an `actions` array. Each item also includes source commit, image digest, trigger metadata, status, readiness result, failure reason, credential and secret-set ID/version references, and available `rollback`, `redeploy`, `cancel`, `delete`, or `referenced` actions. `delete` is available for terminal deployments that are safe to clean up. `referenced` means deleting the deployment will clear predecessor and rollback-target links from other history rows, so the deleted version can no longer be selected for rollback. Redeploy is available for active deployments and the latest failed attempt for each service. It never returns encrypted payloads or plaintext values. Actor is `null` until deployments store a separate authenticated actor field.

`GET /api/admin/deployment-history?limit={1..100, default 50}&offset={n}` returns the same fields across all projects as `{ "items", "total", "limit", "offset" }`, adding `projectId` and `projectSlug` per item and the booleans `canRedeploy`, `canRollback` and `canCancel` instead of an `actions` array.

Deployment status values: `queued`, `building`, `starting`, `health-checking`, `ready`, `active`, `superseded`, `failed`, `cancelled`, `rolled-back`. `rollback` is offered only for a `superseded` deployment while another deployment of the same service is `active`.

#### Deployment actions

All three take no request body, are production-only, and require `deployments.manage`.

- `POST /api/admin/projects/{slug}/deployments/{id}/redeploy` — `202 { "deploymentId": "<new id>", "status": "queued" }`; `409 redeploy_unavailable` unless `canRedeploy`.
- `POST /api/admin/projects/{slug}/deployments/{id}/rollback` — `202 { "deploymentId": "<new id>", "status": "queued" }`. The id is the new rollback deployment, not the target; `409 rollback_unavailable` unless `canRollback`.
- `POST /api/admin/projects/{slug}/deployments/{id}/cancel` — `200 { "deploymentId": "<id>", "status": "cancelled" }`; `409 deployment_cancel_unavailable` once cutover has begun.

Poll the history endpoint to follow the new deployment.

### GET /api/admin/projects/{slug}/deployments/{id}/diagnostics

Returns `{ "deploymentId", "status", "step", "errorMessage", "logs" }`: the deployment status, current step, error message, and the most recent 16,000 characters of deployment output as one plain-text string (no timestamps or structure; the Docker state, exit code and health-check lines described below are appended as plain text). Output is redacted against resolved deployment environment values and GitHub installation tokens before it is shown. Before a failed or unstable candidate is removed, Gatekeeperd appends its Docker state, restart count, exit code, OOM-kill flag, Docker error, timestamps, recent Docker health-check output, and up to 100 stdout/stderr log lines. This can distinguish common causes such as OOM kills, process exit codes, and failed Docker health checks; Docker may report some fields as unavailable after an automatic restart. Use this endpoint to inspect clone, image build/pull, readiness, candidate startup, and cutover failures; the project deployment history UI loads it when a failed attempt is expanded.

### DELETE /api/admin/projects/{slug}/deployments/{id}

Permanently deletes a deployment history record. Only terminal deployments (`failed`, `cancelled`, `superseded`, or `rolled-back`) that are not active or needed by a repair-required route may be deleted. Links from other deployments that identify this record as their predecessor or rollback target are cleared in the same transaction, and the deleted version can no longer be selected for rollback. If a terminal record still points to a Docker container, the API checks that it is not used by another active route, force-removes the container when present, and clears the persisted runtime pointer before deleting the record. Active, in-progress, active-runtime, and repair-required deployments are rejected with `409 Conflict`; Docker inspection or cleanup failures return an error without deleting the record. The associated execution and legacy job snapshots are removed; the desired configuration snapshot is retained for future deployments. Audit logs, payments, payment events, and notifications are retained. Successful deletion returns `204 No Content` and writes a `deployment_deleted` audit entry.

### POST /api/admin/projects/{projectId}/secret-sets/rotate-and-deploy

Creates an immutable secret-set version, updates the desired configuration reference, and queues a deployment in one database transaction. Request is `{ "secretEnv": { "KEY": "value" } }`. Returns `202 Accepted` with the queued deployment ID. Values are write-only and are not echoed in the response.

### GET /api/admin/provider-credentials

Lists provider credential metadata only. Optional `provider` (`docker`, `github`) and `type` (`registry`, `app_private_key`, `webhook_secret`) filters. Payloads are never selected for this response.

Docker Hub/registry provider credentials connect through `PUT /api/admin/registries/{registry}`. GitHub webhook secrets and App private keys rotate through `PUT /api/admin/github/credentials/{webhook_secret|app_private_key}`. These routes accept a value once and return only write-only/version metadata; later list/detail requests never return plaintext. Deployment workers resolve registry authentication from the centrally managed credential for the image registry. Each deployment execution snapshots the credential reference used for that run.

### PATCH /api/admin/projects/{slug}
Update project fields.

**Request (any subset):**
```json
{
  "name": "New Name",
  "amountDue": 6000.00,
  "dueDate": "2026-08-15",
  "clientEmail": "newemail@acme.com"
}
```

**Response:** Updated project object.

**Notes:**
- Deployment source and runtime settings are managed through the project setup API.

### POST /api/admin/projects/{slug}/adjustments
Append a financial adjustment without overwriting the project’s original charge or payment history.

**Request:**
```json
{
  "type": "ADDITIONAL_CHARGE",
  "amount": 500.00,
  "reason": "Added reporting feature"
}
```

`type` must be `ADDITIONAL_CHARGE` or `DISCOUNT`; `amount` must be greater than zero. The response includes the actor, adjustment, old balance, and new balance. The operation writes a detailed `project_adjustment` audit entry.

### DELETE /api/admin/projects/{slug}
Archive a project (soft delete). Sets `deleted_at`, blocks gating, and **preserves** payments, payment events, and audit log for reporting.

**Response:** `204 No Content`

**Notes:**
- Does not stop or remove the active deployment runtime.
- Best-effort nginx cleanup is attempted (`sites-available/sites-enabled` removal + reload) so orphan nginx configs don't continue pointing at archived slugs.
- Clears the Redis gate cache; the slug behaves as unknown to nginx/Traefik after archive.
- The slug stays reserved while archived (cannot create a new project with the same slug).
- Writes an audit log entry with action `project_archived`.

### POST /api/admin/projects/{slug}/block
Manually block a project (`manual_block`). The block applies to every service under the project.

**Request:**
```json
{
  "reason": "Client requested suspension",
  "blockReasonCode": "suspended_by_request",
  "blockReasonNote": "Suspended at the client's request until 1 Oct."
}
```

- `reason` (required, non-blank) — audit reason recorded on the `blocked` audit entry.
- `blockReasonCode` (optional) — `payment`, `manual_hold` (default), `abuse_tos`, `suspended_by_request` or `other`. Unknown values return `400 invalid_block_reason_code`.
- `blockReasonNote` (optional, max 500 characters) — note stored with the block; defaults to `reason`. When omitted, `reason` itself must be at most 500 characters. Violations return `400 invalid_block_reason_note`.

**Response:**
```json
{
  "status": "blocked",
  "slug": "acme-corp"
}
```

**Notes:**
- Immediately invalidates the gate cache so the gate starts returning 402 within seconds.
- Writes an `audit_log` entry with action `blocked`.

### POST /api/admin/projects/{slug}/unblock
Manually unblock a project (set back to active).

**Request:** `{ "reason": "Payment received manually" }`. Only `reason` (required, non-blank) is accepted; there is no note field on unblock.

**Response:**
```json
{
  "status": "active",
  "slug": "acme-corp"
}
```

**Notes:**
- Immediately invalidates the gate cache so the gate starts returning 200 within seconds.
- Writes an `audit_log` entry with action `unblocked`.

### POST /api/admin/projects/{slug}/services/{serviceId}/payment/initialize
Generate a Paystack payment link for one service of a project (requires `payments.manage`). There is no project-level initialize route; payments are always attributed to a service.

**Request:**
```json
{
  "email": "john@acme.com",
  "amount": 2500.00
}
```

`email` must be present (an empty string uses the customer email on file). `amount` is optional and defaults to the full available balance. Partial amounts are supported; the server rejects amounts above the available balance, including amounts already reserved by pending payments.

If pending provider transactions are the only thing reserving the requested balance, Gatekeeperd verifies them with the provider before rejecting a retry. Confirmed or abandoned transactions update the available balance immediately; transactions still pending remain reserved.

**Response:**
```json
{
  "paymentLink": "https://paystack.com/pay/abc123",
  "payment_link": "https://paystack.com/pay/abc123"
}
```

`paymentLink` is canonical. `payment_link` is a deprecated alias (`null` with `Prefer: naming=camel`).

**Errors:** `400 invalid_request` / `invalid_payment_amount` / `invalid_service_id`, `404`, `409` (balance reserved or nothing due), `429`, `502 paystack_error`, `503`.

**Notes:**
- The amount is reserved against that service's Gatekeeper invoice and the payment is attributed to that service. Scribed is not sent payment events; it is called only when Gatekeeper requests a document.
- Creates a pending `payments` row with the Paystack reference.
- The client pays via the returned link. After successful payment, Paystack sends a webhook to `/api/paystack/webhook`, which activates the project.

### Scribed document-service settings

`GET /api/admin/integrations/scribed` returns Scribed's base URL, token status, whether a Scribed bootstrap token is configured, and encrypted credential version. It never returns either Scribed token. `POST /api/admin/integrations/scribed/import-env` accepts either a scoped token from `SCRIBED_API_CLIENT_TOKEN` or Scribed's administrator token from `SCRIBED_API_TOKEN`. With an administrator token, Gatekeeperd registers its API client automatically and stores only the returned scoped token encrypted using `DEPLOYMENT_SECRETS_KEY`. Configure `SCRIBED_BASE_URL` and `SCRIBED_API_TOKEN` in Gatekeeperd's environment; no Scribed UI or token copying is required.

`POST /api/admin/integrations/scribed/register` remains available for explicit administrator-token-based client registration and accepts Gatekeeperd's profile (`name`, `address`, `contactEmail`, `phone`) and the Scribed administrator token. The Settings UI uses the environment bootstrap flow instead.

`GET /api/admin/integrations/scribed/profile` reads Gatekeeperd's business profile from Scribed using the stored scoped token. `PUT /api/admin/integrations/scribed/profile` updates it using that token; it accepts `name`, `address`, `contactEmail`, and `phone`. No Scribed administrator token is required for profile changes after registration.

`POST /api/admin/integrations/scribed/health` checks Scribed's dependency health endpoint and verifies that its configured API client token is accepted. Gatekeeper sends invoice snapshots to `POST /generate/invoice` and persisted payment receipts to `POST /receipts`, using an idempotency key derived from the Gatekeeper payment ID. Invoice snapshots carry the stable Gatekeeper service UUID, invoice creation date, adjustment lines, paid-to-date amount, and current balance; they do not claim Scribed verification because they are rendered from Gatekeeper's billing ledger rather than persisted as Scribed documents.

Scribed is a document processor only. Gatekeeper owns payment records, invoice balances, and access decisions; Scribed does not receive payment webhooks or ledger synchronization events.

### GET /api/admin/projects/{slug}/audit
Get the audit log for a project. A bare array (not paged), newest first.

**Response:**
```json
[
  {
    "id": "uuid",
    "projectId": "uuid",
    "action": "payment_received",
    "actor": "system",
    "reason": "payment_received via webhook",
    "createdAt": "2026-07-28T12:00:00+03:00"
  }
]
```

### GET /api/admin/audit
Get audit entries across all projects, paged (requires `audit.read`). Always a page object.

**Query parameters (all optional):** `limit` (1–500, default `50`), `offset` (default `0`), `q` (free text), `action` (exact action), `sort` (default `createdAt`), `direction` (`asc` or `desc`, default `desc`).

**Response:**
```json
{
  "entries": [ { "id": "uuid", "projectId": "uuid", "action": "blocked", "actor": "admin@example.com", "reason": "Client requested", "createdAt": "2026-07-28T12:00:00+03:00" } ],
  "total": 120,
  "limit": 50,
  "offset": 0,
  "hasMore": true
}
```

### GET /api/admin/payments
List payments across projects, paged (requires `payments.read`).

**Query parameters (all optional):** `status` (`pending`, `success`, `failed`, `abandoned`, `reversed`), `project_slug`, `from`, `to` (dates, `YYYY-MM-DD`), `limit` (1–500, default `100`), `offset`.

**Response:**
```json
{
  "payments": [
    {
      "id": "uuid",
      "projectId": "uuid",
      "projectName": "Acme Corp",
      "projectSlug": "acme-corp",
      "serviceId": "uuid",
      "provider": "paystack",
      "providerReference": "ref_xxx",
      "paystackReference": "ref_xxx",
      "amount": 5000.00,
      "currency": "KES",
      "gatewayStatus": "success",
      "verifiedVia": "webhook",
      "paidAt": "2026-07-28T12:00:00+03:00",
      "createdAt": "2026-07-28T11:00:00+03:00"
    }
  ],
  "total": 1,
  "limit": 100,
  "offset": 0
}
```

`provider` is `paystack`, `mpesa` or `cash`. `providerReference` is canonical; `paystackReference` is a deprecated alias with the same value that is not removed by `Prefer: naming=camel` yet. `serviceId` and `currency` can be `null` on payments recorded before they were stored.

### GET /api/admin/projects/{projectId}/payments
List payments for a project UUID with pagination (`limit` default `25`, max `500`; `offset`). Response: `{ "payments": [...], "total", "limit", "offset", "hasMore" }`. Use the service-specific payments endpoint when a service scope is needed.

### POST /api/admin/services/{serviceId}/payments/cash
Record a cash payment for a service (requires `payments.manage`). The backend resolves the owning project from the service for payment storage and currency validation. Partial payments are accepted, provided they do not exceed the service's remaining balance and use its currency. The legacy project-scoped route `/api/admin/projects/{projectId}/services/{serviceId}/payments/cash` remains available and verifies that the service belongs to that project.

Request body:

```json
{
  "amount": 500,
  "currency": "KES",
  "paidAt": "2026-09-20T10:30:00",
  "receiptNumber": "CASH-1001",
  "notes": "Received in person"
}
```

- `amount` (required, greater than zero).
- `currency` (optional) defaults to the project currency and must match the service invoice.
- `paidAt` (optional) is ISO-8601, either a local date-time (`2026-09-20T10:30:00`, taken as Nairobi time) or one with an offset (`2026-09-20T10:30:00+03:00` or `...Z`, converted to Nairobi time). It defaults to now. Any other format returns `400 invalid_paid_at` instead of silently using the current time.
- `receiptNumber` (optional) is stored as reference `cash-{receiptNumber}`; a random reference is used when omitted. Reusing the same receipt number is rejected rather than creating a duplicate payment.

**Response:** `201 Created`
```json
{
  "provider": "cash",
  "reference": "cash-CASH-1001",
  "status": "success"
}
```

**Errors:** `400 invalid_service_id`, `400 invalid_paid_at`, `400 payment_capture_rejected` (amount not positive, over the invoice balance, currency mismatch, or duplicate receipt), `404 service_not_found`. Fetch the new payment from the payments list (`provider=cash`).

### GET /api/admin/projects/{projectId}/services/{serviceId}/invoice
Return the Gatekeeper invoice and payment summary for a service. Admin payment capture screens use this endpoint to select a service and constrain the amount to its available balance. It returns `404 invoice_unavailable` when the service has no invoice.

**Query parameters (all optional):**
- `status` — filter by `gateway_status` (`pending`, `success`, `failed`, `abandoned`, `reversed`)
- `project_slug` — filter to one project
- `from`, `to` — ISO date range on `paid_at` (falls back to `created_at` when pending)
- `limit` (default `100`, max `500`)
- `offset` (default `0`)

**Response:**
```json
{
  "payments": [
    {
      "id": "uuid",
      "projectId": "uuid",
      "projectName": "Acme Corp",
      "projectSlug": "acme-corp",
      "paystackReference": "ref_xxx",
      "amount": 5000.00,
      "gatewayStatus": "success",
      "verifiedVia": "webhook",
      "paidAt": "2026-07-28T12:00:00+03:00",
      "createdAt": "2026-07-28T11:00:00"
    }
  ],
  "total": 1,
  "limit": 100,
  "offset": 0
}
```

### GET /api/admin/projects/overdue
Active projects past their due date, sorted by days overdue descending (JWT required).

**Response:**
```json
[
  {
    "slug": "acme-corp",
    "name": "Acme Corp",
    "clientName": "John Doe",
    "clientEmail": "john@acme.com",
    "dueDate": "2026-07-20",
    "daysOverdue": 8,
    "gracePeriodDays": 3,
    "willAutoBlockOn": "2026-07-23",
    "amountDue": 5000.00
  }
]
```

## Nginx Management Endpoints (JWT Required)

### GET /api/admin/dashboard/summary

Returns one authenticated dashboard payload containing project status counts, payment status counts, revenue totals, integration outbox counts, Nginx site counts, and runtime metrics. Requires `operations.read`.

```json
{
  "generatedAt": "2026-07-28T12:00:00+03:00",
  "projects": { "active": 12, "blocked": 2, "manual_block": 1 },
  "payments": { "success": 30, "pending": 5, "failed": 7 },
  "revenue": { "thisMonth": "15000.00", "lastMonth": "9000.00" },
  "integrations": { "outboxPending": 0, "outboxProcessing": 0, "outboxDeadLetter": 0, "outboxDelivered": 41 },
  "nginx": { "healthy": 10, "drifted": 1, "availableSites": 11, "enabledSites": 11 },
  "metrics": { "gate.check": 1204 },
  "certificateAlerts": []
}
```

The count sections are maps that omit zero-count keys; treat a missing key as `0`. `revenue` values are decimal strings. `metrics` keys are open-ended process counters and not a stable contract. `GET /api/admin/dashboard/sites?status={status}&limit={1..500, default 100}&offset={n}` lists Nginx sites as `{ "sites": [...], "total", "limit", "offset", "hasMore" }`; `status` is one of `healthy`, `drifted`, `docker_down`, `dead_config`, `disabled`, `error`.

### GET /api/admin/nginx/config/{slug}

Returns the live `sites-available/{slug}` file as text, file metadata, enabled-link state, and parsed `server`/`location` blocks. This is the primary inspection endpoint for diagnosing Nginx without SSH.

The response also includes SHA-256 fingerprints and `drifted`. Drift is true when the live file differs from the last configuration successfully applied or rolled back through Gatekeeperd.

### GET /api/admin/nginx/diagnostics

Runs `nginx -t` on the host and returns the exit code, timestamp, validity, and complete command output as `{ "valid", "exitCode", "output", "checkedAt" }` (plain-text `output`). A failing configuration is still `200` with `valid: false`; read `valid`, not the HTTP status. Requires `nginx.read`.

`POST /api/admin/nginx/test` performs the same validation on demand.

### Custom Nginx locations

`POST /api/admin/nginx/config/{slug}/custom-blocks` adds an application-specific location to an enabled Gatekeeperd-managed site. The request body is `{ "path": "/socket.io/", "directives": "proxy_http_version 1.1;\\nproxy_set_header Upgrade $http_upgrade;" }`. Gatekeeper supplies the site's stable upstream, so custom paths follow deployment cutovers. The response includes the saved custom locations.

`DELETE /api/admin/nginx/config/{slug}/custom-blocks/{id}` removes a saved custom location. Both operations persist the location in the site record, render a staged site config, run `nginx -t`, atomically activate and reload it, and restore the previous saved config on failure. Custom locations automatically receive Gatekeeper's `auth_request` and paywall handling. Core routes and reserved Gatekeeper paths cannot be overridden. Only literal prefix locations are supported; nested blocks and access-control directives are rejected.

### Managed block preview and apply

The legacy `/blocks/{index}/preview` and `/apply` endpoints are retained as read-only compatibility endpoints and reject edits. Generated server, bypass, upstream, auth, and paywall blocks are protected. Use the custom location endpoints above to add or remove app-specific routing.

Custom locations are stored in `sites.custom_nginx_locations`, so normal site regeneration preserves them. Gatekeeper injects the site's `proxy_pass`, auth, and paywall handling automatically. User directives cannot replace the upstream or alter gate access control.

`GET /api/admin/nginx/config/{slug}/versions` lists available configuration backups. `POST /api/admin/nginx/config/{slug}/rollback/{backup}` restores a selected backup, validates it, reloads Nginx, and restores the current version if anything fails.

`POST /api/admin/nginx/rollback/{slug}` is a convenience wrapper: it resolves the latest backup and delegates to the same selected-backup rollback implementation. Both endpoints return the same response shape and use the same validation, activation, reload, hash, and audit flow.

Successful block updates and rollbacks are recorded in the project audit log.

## Deployment operations

### GET /api/admin/logs

Returns recent structured entries from the Gatekeeperd bootstrap and blue/green slot systemd journals. This endpoint requires the admin JWT and journal-read permission for the Gatekeeperd service account. The reader scans up to the latest 10,000 journal entries per request; the response marks when that window was truncated.

Query parameters:

- `limit`: rows per page, 1–100 (default 25).
- `offset`: zero-based row offset (default 0).
- `search`: case-insensitive match across timestamp, level, source, message, request ID, and stack trace (maximum 200 characters).
- `level`: exact severity filter (`TRACE`, `DEBUG`, `INFO`, `WARN`, `ERROR`, or `FATAL`).

Time-range filters (`since`/`until`) are not supported; the window is always the latest 10,000 journal entries. Invalid `limit`, `offset` or `level` return `400` (`invalid_limit`, `invalid_offset`, `invalid_level`). The response includes the filtered page and total, `hasMore`, a truncation flag, and summary counts for the scanned window. Success and error rates are calculated from Ktor HTTP access log statuses (2xx/3xx versus 4xx/5xx). Values resembling credentials, authorization headers, and URL passwords are redacted before returning entries. If the system journal cannot be read, the endpoint returns `503 logs_unavailable`.

### GET /api/admin/nginx/error-logs

Returns the most recent Nginx error-log lines from `/var/log/nginx/error.log`. Accepts optional `lines` from 1 to 500 (default 200). Query values resembling passwords, tokens, secrets, API keys, or authorization values are redacted. Requires the `nginx.read` permission and a Gatekeeperd service account that can read the Nginx error log.

Registry credentials are managed through `GET /api/admin/registries`, `PUT /api/admin/registries/{registry}`, and `DELETE /api/admin/registries/{registry}`. PUT creates or rotates an immutable credential version; prior versions are marked superseded and retained. Passwords are AES-256-GCM encrypted at rest and never returned. DELETE retires the current version while retaining its record. The deployment worker performs registry-scoped `docker login --password-stdin` before push/pull operations.

`GET /api/admin/provider-credentials` and `GET /api/admin/provider-credentials/{id}` return provider credential metadata and version history only (provider, type, display name, scope, version, rotation/audit timestamps, and current/superseded state). They never return encrypted payloads or plaintext values. These endpoints are JWT-protected.

Deployment administration is JWT-protected:

- Configure and deploy through `/api/admin/project-setup/projects/{projectId}/source-runtime` and `/deploy`. Projects and configurations are bound by required `project_id`; the project slug is not used to resolve deployment ownership.
- `GET /api/admin/deployment-history` returns paginated canonical deployment history across projects and marks active or latest-failed deployments as redeployable. `GET /api/admin/projects/{slug}/deployments/history` returns one project's history and supported actions. These responses expose only credential/secret version references.
- Redeploy, cancel, and rollback use `/api/admin/projects/{slug}/deployments/{id}/redeploy`, `/cancel`, and `/rollback`. Cancellation is available while a deployment is queued, building, starting, or checking readiness; it is disabled once cutover begins. Rollback creates a new canonical deployment with an explicit prior-deployment reference.
- `GET /api/admin/deployments/reconciliation` compares canonical active deployment records with their Docker runtime and managed nginx target. It reports drift only and takes no corrective actions.
- The job-based global deployment endpoints and configuration-ID update/redeploy routes were removed. The worker queue remains internal.
- `POST /api/admin/system/prune?dryRun=true&imagePrefix=owner/image` performs reference-aware Docker image cleanup. It never runs `docker system prune`; active container images and the current/previous deployment images are preserved. The response reports candidate image sizes and reclaimed bytes, and every cleanup is written to the audit trail. Omit `dryRun` or set it to `false` to remove candidates.
- `POST /api/integrations/github/webhook` accepts signed GitHub events. `X-GitHub-Delivery` is required and is persisted for idempotency; duplicate deliveries are acknowledged without queueing another deployment.
- `PUT /api/admin/github/credentials/{type}` creates or rotates a GitHub App private key (`app_private_key`) or webhook HMAC secret (`webhook_secret`) encrypted at rest. Send `{ "value": "..." }`; the response contains metadata and `writeOnly: true`, never the value. Earlier versions remain available as superseded records. Existing `GITHUB_APP_PRIVATE_KEY_PATH` and `GITHUB_WEBHOOK_SECRET` settings remain fallbacks during rollout.

Container readiness and gateway cutover are separate deployment stages. A candidate that passes its Docker/process/port readiness check moves to `ready`, with `healthCheckResult: passed`. If an enabled managed Nginx site exists, its route must validate and reload before the candidate becomes `active` and the previous runtime is retired. A failed cutover keeps the old route and runtime while retaining the healthy candidate for retry after worker restart. If there is no enabled managed site, deployment activation does not create an Nginx config and does not wait for TLS certificate setup. If old-runtime retirement fails, the worker restores the old site config and retries cutover. A post-activation Docker cleanup error is logged while the candidate remains active.

These endpoints manage nginx site configurations for client projects. They require `nginx` CLI and `systemctl` access on the host.

### GET /api/admin/nginx/configs
Lists the actual files found in `sites-available` and `sites-enabled`, including their filename, parsed server names and listen ports, availability/enabled state, Gatekeeperd identity markers, database tracking status, and orphan status. Each config is classified as `gatekeeper_managed` or `manual`; files matching `GATEKEEPERD_SELF_DOMAIN` are classified internally as `self` and omitted from admin results and actions.

### GET /api/admin/nginx/manual-configs/{filename}
Returns a manual config's parsed domains/ports, availability and enabled state, and full file contents for review. Gatekeeper-managed configs and the excluded self-domain are rejected.

### POST /api/admin/nginx/manual-configs/{filename}/disable
Requires `{"confirm":true}`. Creates a timestamped backup, preserves the config in `sites-available`, removes its `sites-enabled` entry, runs `nginx -t`, and reloads nginx. On validation/reload failure it restores the enabled entry. The response identifies any enabled, tracked Gatekeeper configs that match the manual config's domains and listen ports; if another enabled config competes for that route, the manual config is restored and the request fails.

### DELETE /api/admin/nginx/manual-configs/{filename}
This is a separate confirmed step and only accepts an already-disabled manual config. It creates another timestamped backup, deletes the config from `sites-available`, and verifies `nginx -t`; if validation fails, it restores the source file.

### GET /api/admin/nginx/wizard/context/{slug}
Fetch nginx state for a project's selected service, its active deployment's resolved upstream host/port and runtime health, and certificate options. Pass `serviceId` as a query parameter; when omitted, the default service is used. `configuredPort` is the Docker-published host port nginx should use, not the container port. `configuredContainerPort` identifies the selected container-side port, and `publishedPorts` contains all available container-to-host bindings. To route a service with multiple published ports, send `containerPort` in the enable/validate request; Gatekeeper validates it against the running container and persists the selection for future redeploys. `domain` is null when the selected service has no saved gateway domain; Gatekeeper does not substitute the project domain.

**Response:**
```json
{
  "slug": "acw",
  "serviceId": "b0ee7a11-1a47-4fcb-9325-4e6c704f0311",
  "domain": null,
  "nginxEnabled": false,
  "resolvedUpstreamHost": "127.0.0.1",
  "configuredPort": 32768,
  "configuredContainerPort": 8000,
  "publishedPorts": {"8000": 32768, "8765": 32769},
  "runtimeHealth": "running",
  "installedCertificates": ["example.com"],
  "resolvedCertificateDomain": "example.com"
}
```

### POST /api/admin/nginx/wizard/validate
Wizard helper: validate a selected service domain binding and return a config preview without applying changes.

The selected service must have a saved gateway domain. Otherwise the request returns `service_domain_required`.

**Request:** same structured body as `POST /api/admin/nginx/enable`.

**Response:** same shape as `POST /api/admin/nginx/enable`, but `message` indicates no changes were applied.

### GET /api/admin/nginx/status/{slug}
Check if a project has an nginx site configured and enabled, and whether SSL is set up.

**Response:**
```json
{
  "enabled": true,
  "configPath": "/etc/nginx/sites-available/acw",
  "enabledPath": "/etc/nginx/sites-enabled/acw",
  "port": 9921,
  "sslEnabled": true,
  "certificateDomain": "example.com",
  "domain": "acw.mikesplore.me"
}
```

**Notes:**
- `enabled` is `true` only if both the sites-available file exists AND the symlink in sites-enabled exists.
- `sslEnabled` is `true` if Gatekeeper can find a usable certificate for the project's `domain` (either a direct match, or a parent domain certificate).
- `port` comes from the active deployment runtime record for Docker-discovery sites.

### POST /api/admin/nginx/enable
Generate and enable an nginx site config for the selected service domain binding. The service ID, domain, and binding ID are required together. Gatekeeper verifies that the binding belongs to the service, is bound, and has the supplied domain.

**Request:**
```json
{
  "serviceId": "b0ee7a11-1a47-4fcb-9325-4e6c704f0311",
  "domain": "app.example.com",
  "domainBindingId": "9f6fcb7a-625a-4bc5-8827-56ff516eed55",
  "requireSsl": false
}
```

- `domain` must match the selected bound domain (case-insensitive; an optional trailing dot is ignored).
- `requireSsl` is optional. If `true` (the wizard default), the request fails when no certificate is found. If `false`, the site is enabled without SSL (port 80) when no certificate is found.

**Response:**
```json
{
  "success": true,
  "message": "Nginx site enabled and reloaded successfully",
  "config": "server {\n    listen 443 ssl;\n    ...\n}",
  "appPort": 9921,
  "sslEnabled": true,
  "certificateDomain": "example.com",
  "deploymentConnected": true
}
```

**Notes:**
- Validates that the project's Docker container is running before creating the config (works even when gatekeeperd runs in Docker).
- If Docker reports published ports for the container, Gatekeeper checks the expected upstream host port against the published host side of the mapping (for example, `32768` in `32768:9921/tcp`). The application protocol defaults to HTTP; public TLS terminates at nginx.
- If Docker is unavailable or the project doesn't encode a container name, Gatekeeper falls back to a fast TCP connect probe on `127.0.0.1:{port}`.
- Creates a file in `sites-available/{slug}` and a symlink in `sites-enabled/{slug}`.
- Runs `nginx -t` and `systemctl reload nginx`. If reload fails, the site is disabled and an error is returned.
- Before validation or creation, scans all available and enabled nginx config files for overlapping `server_name` patterns on a shared listen port. HTTP `409` errors identify an existing manual config (`nginx_manual_config_conflict`), an unlinked Gatekeeper config (`nginx_stale_managed_config_conflict`), an already linked Gatekeeper config (`nginx_managed_config_conflict`), or a protected self-domain conflict (`nginx_self_domain_conflict`). The response `data.conflicts` lists the filename, classification, domains, and overlapping ports.
- The generated config follows the standard gatekeeperd pattern with `auth_request`, paywall named location, and `/api/gate/` bypass.
- When the selected service already has an active production runtime, enabling the site also switches it to the stable deployment upstream. The response reports `deploymentConnected`; if no active runtime is available or the safe switch cannot complete, the site remains enabled on its validated route and can be connected later from its site page.
- The upstream protocol defaults to HTTP. Use `upstreamScheme: "https"` only when the application itself serves HTTPS.

### POST /api/admin/nginx/disable/{slug}
Disable (unlink) an nginx site without removing the config file.

**Notes:**
- This endpoint does not require an existing project record; it can be used to clean up orphan nginx configs by slug.

**Response:**
```json
{
  "success": true,
  "message": "Nginx site disabled and reloaded successfully"
}
```

### POST /api/admin/nginx/remove/{slug}
Remove an nginx site completely (both sites-available file and sites-enabled symlink).

**Notes:**
- This endpoint does not require an existing project record; it can be used to clean up orphan nginx configs by slug.

**Response:**
```json
{
  "success": true,
  "message": "Nginx site removed and reloaded successfully"
}
```

### GET /api/admin/nginx/upstream-migration
Report-only preview of persisted sites that can be converted from inline upstreams to stable per-service nginx upstreams. Sites using `docker_discovery` without an active deployment are reported as `needs_adoption_first`.

### POST /api/admin/nginx/upstream-migration/sites/{siteId}
Apply the upstream conversion for one site. The site must have a deployment configuration and active runtime. Legacy `explicit_port` values are treated as the primary container port; conflicting configured values are rejected for manual resolution. The operation changes only that site and its service include and restores saved files if validation, reload, or probe fails.

### POST /api/admin/nginx/upstream-migration/sites/{siteId}/rollback
Restore the site's nginx configuration from the backup returned as `backupName` by the apply endpoint, restore its previous upstream kind, and remove the generated service include. The request body is `{ "backupName": "<saved backup name>" }`. The endpoint reports `rolled_back_include_cleanup_pending` if nginx config rollback succeeds but include cleanup fails.

### POST /api/admin/nginx/upstream-repair/{serviceId}
Explicitly repair a deployment-managed service's nginx include to its active runtime. Add `?environment=<name>` for a non-production deployment. This operation verifies that the persisted active Docker container is running and still exposes the persisted host port, then runs under the host nginx mutation lock and clears that environment's `repair_required` cutover state only after nginx validation, reload, and the local probe succeed. New deployments for a repair-required service are rejected before port allocation.

Managed site configs use `gk_<service UUID without hyphens>` as their stable upstream. Nginx loads per-service include files from `NGINX_UPSTREAM_INCLUDE_DIR`; Gatekeeperd creates/checks that directory at startup and fails startup if nginx does not include it inside `http {}`. Cutover probes directly against the candidate and through nginx using a loopback-only probe location that bypasses payment gating only for local requests.

The endpoint repairs the selected environment and requires the service's nginx site to still exist and be `DEPLOYMENT_MANAGED`. If the nginx site was deleted, recreate or adopt the site first; the endpoint cannot infer the deleted site's domain or TLS settings. The generated include filename is `<service UUID>.conf`, while the upstream block name is `gk_<service UUID without hyphens>`.

Deployment history responses include `cutoverState`, `cutoverError`, `runtimeContainerName`, `runtimeHostPort`, `runtimePorts`, `runtimePresent`, `runtimeState`, and `restartCount`. Docker-backed history reads reconcile an active record to `failed` when its container is missing or not running. Candidate deployments fail and are cleaned up when Docker reports at least three restarts within a 60-second window; cutover is also stopped if the candidate is no longer running. These fields identify whether a failure reached route switching or rollback, which persisted runtime port Gatekeeperd used as the repair target, and the observed runtime state.

## SSL Certificate Management Endpoints (JWT Required)

These endpoints manage Let's Encrypt certificates via `certbot`.

### GET /api/admin/nginx/certificate/list
List installed certificates found under `/etc/letsencrypt/live`.

**Response:**
```json
{
  "certificates": [
    {
      "certificateDomain": "example.com",
      "certificatePath": "/etc/letsencrypt/live/example.com/fullchain.pem",
      "privateKeyPath": "/etc/letsencrypt/live/example.com/privkey.pem",
      "certificateExpiresAt": "2026-10-22T00:00:00Z",
      "certificateDaysRemaining": 29,
      "renewalStatus": "active"
    }
  ],
  "managerReady": true,
  "managerMessage": null
}
```

The endpoint reads the installed certificate's expiry and synchronizes `expires_at` and `renewal_status` in the `certificates` table. `renewalStatus` is `active`, `expired`, or `unknown` when the certificate file cannot be parsed.
`managerReady` reports whether Certbot, the restricted Gatekeeperd helper, and its non-interactive sudo permission are available. When false, `managerMessage` explains the server-side setup issue; install/renew/remove endpoints return the same actionable message.

### POST /api/admin/nginx/certificate/install
Install an SSL certificate for a domain using certbot's nginx plugin.

**Request:**
```json
{
  "domain": "example.com",
  "email": "admin@example.com"
}
```

**Response:**
```json
{
  "domain": "example.com",
  "installed": true,
  "certificatePath": "/etc/letsencrypt/live/example.com/fullchain.pem",
  "privateKeyPath": "/etc/letsencrypt/live/example.com/privkey.pem"
}
```

**Notes:**
- Requires `certbot` to be installed on the host.
- Runs the root-owned `gatekeeperd-certbot` helper through non-interactive `sudo` so Certbot can write to its system directories. The CI artifact includes the helper, and the current `deploy.sh` installs it and configures the service account's restricted sudoers rule. See the [staging deployment guide](staging-deployment.md#certbot-certificate-management) for setup.
- In DEV, certificate install/renew/remove are disabled by default. The certificate list reports `managerReady: false` with an actionable message, and operations return `503 certificate_manager_unavailable`; opt in only when the restricted helper is configured for the environment.
- The certificate paths follow the standard Let's Encrypt layout.

### POST /api/admin/nginx/certificate/remove/{domain}
Remove an SSL certificate for a domain.

**Response:**
```json
{
  "domain": "example.com",
  "installed": false,
  "certificatePath": null,
  "privateKeyPath": null
}
```

### POST /api/admin/nginx/certificate/renew/{domain}
Check and renew an installed certificate with Certbot. Certbot renews only when the certificate enters its renewal window; this does not force a new issuance. Nginx is reloaded after a successful Certbot check.

Renewal runs synchronously and can take several minutes. The reverse proxy should allow at least a 10-minute read timeout. Certbot output is streamed into the Gatekeeperd service journal while the command runs, and the helper stops after 8 minutes if it does not finish.

Returns `{ "domain": "example.com", "renewed": true, "certificateExpiresAt": "2026-10-22T00:00:00Z", "certificateDaysRemaining": 29, "message": "Certificate renewed successfully" }`. `renewed` is false when Certbot succeeds but the certificate is not due yet.

### GET /api/admin/nginx/certificate/status/{domain}
Check whether an SSL certificate is installed for a domain.

**Response:**
```json
{
  "domain": "example.com",
  "installed": true,
  "certificatePath": "/etc/letsencrypt/live/example.com/fullchain.pem",
  "privateKeyPath": "/etc/letsencrypt/live/example.com/privkey.pem"
}
```

---

### GET /api/admin/revenue
Revenue summary from successful payments (JWT required).

**Query parameters:**
- `months` (default `6`, clamped to 1–24) — number of months in the `byMonth` series. There is no `period` parameter; the totals are always the current and previous calendar month.

**Response:**
```json
{
  "totalThisMonth": 15000.00,
  "totalLastMonth": 9000.00,
  "currency": "KES",
  "byMonth": [
    { "month": "2026-02", "amount": 3000.00 },
    { "month": "2026-03", "amount": 0.00 },
    { "month": "2026-04", "amount": 0.00 },
    { "month": "2026-05", "amount": 0.00 },
    { "month": "2026-06", "amount": 0.00 },
    { "month": "2026-07", "amount": 15000.00 }
  ],
  "totalPayments": 42,
  "successfulPayments": 30,
  "pendingPayments": 5,
  "failedPayments": 7
}
```

---

## Docker Admin Endpoints (JWT Required)

These endpoints manage Docker containers, networks, and images on the host. They require Docker socket access and return `503 Service Unavailable` if Docker is not available.

### POST /api/admin/images/status
Wizard helper: check whether an image is available locally before attempting container creation.

**Request:**
```json
{
  "image": "nginx:latest"
}
```

**Response:**
```json
{
  "image": "nginx:latest",
  "exists": true
}
```

### POST /api/admin/containers/create
Create and start a new Docker container with custom configuration.

Published host ports bind to `127.0.0.1` by default. Public exposure requires `exposePortsPublicly: true` and server policy `DOCKER_ALLOW_PUBLIC_PORT_BINDINGS=true`; wizard validation warns that public ports bypass Nginx payment gating. Without the server policy, requesting public exposure returns `403 public_port_binding_disabled`.

**Request:**
```json
{
  "name": "my-app",
  "projectSlug": "my-app",
  "image": "nginx:latest",
  "ports": {
    "8080": 80,
    "8081": 8080
  },
  "env": {
    "DB_HOST": "postgres",
    "API_KEY": "secret123"
  },
  "runtimeOptions": {
    "command": ["redis-server", "--appendonly", "yes", "--requirepass", "replace-with-secret"]
  },
  "network": "gk-internal",
  "volumes": [
    {
      "hostPath": "/data/app",
      "containerPath": "/app/data",
      "readOnly": false
    }
  ],
  "restartPolicy": "unless-stopped",
  "pullImage": true,
  "pullViaCli": false
}
```

- `name` (required unless `projectSlug` provided): Container name
- `projectSlug` (optional): If `name` is omitted/blank, Gatekeeper will auto-name the container using the normalized slug
- `image` (required): Docker image reference (e.g., `nginx:latest` or `nginx`)
- `ports` (optional): Map of host ports to container ports (e.g., `{"8080": 80}`)
- `env` (optional): Environment variables as key-value pairs
- `runtimeOptions` (optional): Container startup command, entrypoint, working directory, or user. Treat command arguments as secrets when they contain credentials.
- `network` (optional): Docker network to connect to (default: `"bridge"`)
- `volumes` (optional): List of volume mounts
- `restartPolicy` (optional): Docker restart policy (`"no"`, `"always"`, `"unless-stopped"`, `"on-failure"`)
- `pullImage` (optional): Pull image before creating container (default: `true`)
- `pullViaCli` (optional): Pull via `docker pull` CLI to reuse host Docker Hub auth (default: `false`)

**Response:** `201 Created`
```json
{
  "id": "abc123def456",
  "name": "my-app",
  "status": "Up 2 seconds",
  "ports": "8080->80/tcp, 8081->8080/tcp"
}
```

**Notes:**
- Validates image availability first (pulls if missing when `pullImage=true`)
- Validates port availability before creating container (returns `409 Conflict` if ports are in use)
- Container is started immediately after creation
- Returns full container info including port mappings
- PostgreSQL and Redis presets use named volumes and the configured internal Docker network. Host ports are optional; publish them only when host-level access is needed.

### GET /api/admin/containers/wizard/context
Wizard helper: fetch Docker container-creation context in one request (networks + internal network info).

**Response:**
```json
{
  "internalNetwork": "gk-internal",
  "internalNetworkExists": true,
  "networks": ["bridge", "gk-internal"]
}
```

### POST /api/admin/containers/wizard/ports/check
Wizard helper: check whether host ports are already in use on the Docker host.

**Request:**
```json
{
  "hostPorts": [8080, 8081]
}
```

**Response:**
```json
{
  "ok": true,
  "conflicts": []
}
```

### POST /api/admin/containers/wizard/validate
Wizard helper: validate and normalize a `CreateContainerRequest` without applying changes (no pull, no create). Normalized published ports default to loopback.

**Request:** same shape as `POST /api/admin/containers/create`

**Response:**
```json
{
  "success": true,
  "message": "Validated successfully (no changes applied)",
  "normalizedRequest": {
    "name": "my-app",
    "image": "nginx:latest",
    "ports": {
      "8080": 80
    },
    "env": {},
    "network": "bridge",
    "volumes": [],
    "restartPolicy": "unless-stopped",
    "pullImage": true,
    "pullViaCli": false
  },
  "imageExists": true,
  "willPullImage": false,
  "networkExists": true,
  "willCreateInternalNetworkIfMissing": false,
  "portConflicts": [],
  "warnings": []
}
```

### GET /api/admin/containers
List Docker containers, paged. Includes stopped containers. Returns a page object, not a bare array.

**Query parameters (all optional):** `search` (case-insensitive name or image), `state` (exact Docker state such as `running`), `limit` (1–500, default `500`), `offset`.

**Response:**
```json
{
  "containers": [
    {
      "id": "abc123def456",
      "name": "acme-container",
      "image": "nginx:latest",
      "status": "Up 2 hours",
      "state": "running",
      "ports": "8080->80/tcp",
      "created": 1722163200
    }
  ],
  "total": 1,
  "limit": 500,
  "offset": 0
}
```

`ports` is one display string, and `created` is Unix epoch seconds. A `503 docker_unavailable` is returned when the Docker socket cannot be reached. Container actions (`start`, `stop`, `restart`, `delete`) and `logs` report Docker failures as `409` (`container_{action}_failed`, `container_logs_failed`); an invalid name is `400 invalid_container_name`.

### GET /api/admin/containers/{name}
Get details for a single container by name or ID prefix. The response is the list item above plus `networks`, `volumes` (`hostPath`, `containerPath`, `readOnly`, `volumeName`), `restartPolicy`, `imageId`, `command`, `entrypoint`, `workingDirectory`, `user`, `environmentKeys` (names only, never values), `labels`, `restartCount`, `oomKilled`, `health` and `ipAddresses`. `404 container_not_found` when absent.

### GET /api/admin/containers/{name}/credentials
Return only the standard PostgreSQL or Redis preset connection fields for a container, including its configured credentials and available Docker-host/network addresses. This JWT-protected endpoint does not return arbitrary environment variables. Redis containers without password authentication return a null password.

### POST /api/admin/containers/{name}/networks/move
Move a container from one attached Docker network to another. Gatekeeperd connects the target network before disconnecting the source, so the container retains network access during the move. The source must currently be attached, and the target must exist and not already be attached. Requires `docker.manage`.

**Request:**
```json
{
  "targetNetwork": "app-network",
  "disconnectFromNetwork": "bridge"
}
```

**Response:**
```json
{
  "container": "acme-container",
  "networks": ["app-network"]
}
```

If Docker connects the target but cannot disconnect the source, the endpoint returns `409 network_move_incomplete` and leaves the container connected to both networks so it does not lose connectivity.

### POST /api/admin/containers/{name}/start
Start a stopped container.

**Response:**
```json
{
  "status": "started",
  "container": "acme-container"
}
```

### POST /api/admin/containers/{name}/stop
Stop a running container.

**Response:**
```json
{
  "status": "stopped",
  "container": "acme-container"
}
```

### POST /api/admin/containers/{name}/restart
Restart a container.

**Response:**
```json
{
  "status": "restarted",
  "container": "acme-container"
}
```

### POST /api/admin/containers/{name}/delete
Delete a container permanently.

**Response:**
```json
{
  "status": "deleted",
  "container": "acme-container"
}
```

**Notes:**
- Uses `force=true` by default to stop running containers before deletion
- Container is removed from Docker host

### GET /api/admin/containers/{name}/health
Get container health/running state.

**Response:**
```json
{
  "container": "acme-container",
  "health": "running"
}
```

Possible `health` values: `"running"`, `"exited"`, `"unknown"`.

### GET /api/admin/networks
List Docker networks.

**Response:**
```json
[
  {
    "id": "abc123",
    "name": "gk-internal",
    "driver": "bridge",
    "scope": "local"
  }
]
```

### POST /api/admin/volumes/prune
Clear Docker volumes not attached to any container. Volumes attached to stopped containers are kept because Docker reports them as in use. Returns a cleanup summary with removed names, skipped in-use count, and failures. The operation is recorded in the audit log.

### POST /api/admin/networks/prune
Clear custom Docker networks with no attached containers. Built-in networks and Gatekeeperd's configured internal network are kept. Returns a cleanup summary with removed names, skipped in-use count, protected count, and failures. The operation is recorded in the audit log.

### POST /api/admin/images/pull
Pull a Docker image from a registry.

**Request:**
```json
{
  "image": "nginx",
  "tag": "latest",
  "pullViaCli": false
}
```

**Response:**
```json
{
  "status": "pulled",
  "image": "nginx:latest"
}
```

**Notes:**
- For private Docker Hub images, set `pullViaCli=true` (or `DOCKER_PULL_VIA_CLI=true`) so pulls use `docker pull` and can reuse the host's Docker auth.

### POST /api/admin/images/delete
Delete a Docker image from the local Docker host.

**Request:**
```json
{
  "image": "nginx",
  "tag": "latest",
  "force": true
}
```

**Response:**
```json
{
  "status": "deleted",
  "image": "nginx:latest"
}
```

**Notes:**
- `force` (optional, default: `true`): Force remove image even if containers are using it
- Image is removed from Docker host

---

## Webhooks (No JWT, Signature Required)

### M-Pesa

`POST /api/mpesa/pay` accepts `{ "serviceId": "<uuid>", "phoneNumber": "<msisdn>", "amount": "<optional whole KES amount>", "projectSlug": "<optional slug>" }`, starts an M-Pesa STK Push, and returns `202` with a pending provider reference. `serviceId` is required; when `projectSlug` is omitted, Gatekeeperd resolves the owning project from the service. The balance is isolated to that service invoice. Kenyan mobile numbers may use `07XXXXXXXX`, `01XXXXXXXX`, `2547XXXXXXXX`, `2541XXXXXXXX`, or `+254...` format; Gatekeeperd normalizes them to `254...` before sending them to Daraja. `amount` defaults to the selected balance; partial requests must be whole KES amounts and cannot exceed the available balance after pending payments. Initiation checks that the project and service are payable, rejects a second pending checkout for the same service and phone, and applies Redis-backed IP, service, and keyed-phone quotas plus a per-service/phone cooldown. Redis failure rejects new M-Pesa pushes with `503`; throttling returns `429` and `Retry-After`. The raw phone number is not stored for this protection. `POST /api/mpesa/callback/{token}` validates the shared callback token, checkout reference, exact amount, and receipt on a successful Daraja callback, then applies the payment directly and records the event for audit. The callback body is Daraja's `Body.stkCallback` object; successful metadata uses `Amount`, `MpesaReceiptNumber`, and optionally `TransactionDate` items. The endpoint acknowledges received callbacks with `{ "ResultCode": 0, "ResultDesc": "Accepted" }`; invalid or unmatched callback events are recorded for reconciliation/audit, while an invalid path token returns the standard `404` error envelope. `MPESA_CALLBACK_URL` is the base callback URL ending in `/api/mpesa/callback`; Gatekeeperd appends `MPESA_CALLBACK_TOKEN` when it sends the STK request. Use HTTPS in production and a random token of at least 32 characters. Gatekeeperd access, telemetry, and error logs redact the callback token; restrict upstream proxy logs that may record the path, and rotate the token during a quiet period after pending prompts have settled. Scheduled reconciliation does not query pending M-Pesa checkouts; an administrator can request a one-off status query when needed.

Required configuration: `MPESA_CONSUMER_KEY`, `MPESA_CONSUMER_SECRET`, `MPESA_SHORT_CODE`, `MPESA_PASSKEY`, `MPESA_CALLBACK_URL`, `MPESA_CALLBACK_TOKEN`, and `MPESA_ENVIRONMENT` (`sandbox` or `production`).

### POST /api/paystack/webhook
Paystack webhook handler. Verifies HMAC-SHA512 signature via `x-paystack-signature` header.
Transient processing errors return `500` so Paystack can retry delivery.

**Headers:**
- `x-paystack-signature`: HMAC-SHA512 of raw request body using `PAYSTACK_SECRET_KEY`

**Request body (example):**
```json
{
  "event": "charge.success",
  "data": {
    "reference": "ref_abc123",
    "amount": 500000,
    "status": "success",
    "metadata": {
      "project_slug": "acme-corp"
    }
  }
}
```

**Responses:**
- `200 OK` — processed successfully
- `200 OK` with `{"status":"already_processed"}` — idempotent duplicate
- `401 Unauthorized` — signature missing or invalid

**Notes:**
- Handles `charge.success`, `charge.failed`, `charge.reversed`, and `transfer.reversed`.
- Every webhook is logged to `payment_events` before business logic runs.
- Webhook events track `received`, `processed`, or `failed` processing status, attempt count, error text, and processing timestamps.
- Administrators can inspect recent events with `GET /api/admin/payment-events?status=failed`; optional `provider=paystack|mpesa` filters the history by provider.
- M-Pesa STK callbacks are stored in the same event history with `provider=mpesa`. Event responses expose only callback metadata and processing outcomes, never the raw callback payload.
- On `charge.success`: marks the scoped service payment success; clears that service's payment block only when its invoice balance reaches zero. It does not clear a project-wide block.
- On `charge.failed`: records failure; does **not** change project status.
- On reversal: a service-scoped payment blocks only that service (without overwriting a manual hold); a legacy unscoped payment blocks the project globally.
- A reconciliation job verifies stale pending Paystack payments via Paystack's verify API (`RECONCILIATION_STALE_MINUTES`, `RECONCILIATION_INTERVAL_MINUTES`). Pending M-Pesa payments are settled from Daraja callbacks; the rate-limited STK query is reserved for explicit administrator checks.
- Must respond quickly (Paystack retries on timeout).

---

## Error Format

All error responses return JSON with a consistent shape:

```json
{
  "error": "error_code",
  "message": "Human-readable description",
  "timestamp": "2026-07-28T12:00:00+03:00",
  "data": { "details": "Additional structured context when provided" }
}
```

The `data` field is omitted when an error has no additional structured context. Expected application errors and unhandled exceptions are translated through the global Ktor `StatusPages` handler into this envelope. Payment-required gate responses and protocol-specific provider acknowledgments retain their documented response formats.

Payment-required responses for blocked backend projects extend this format (camelCase canonical; snake_case aliases may also be present until sunset):

```json
{
  "error": "payment_required",
  "message": "Access has been temporarily paused.",
  "timestamp": "2026-07-28T12:00:00+03:00",
  "paymentLink": "https://paystack.com/pay/xxxx",
  "blockReason": "manual_hold",
  "reasonSource": "service",
  "reasonNote": "Maintenance requested by the customer",
  "service": "frontend",
  "contact": "support@gatekeeper.local"
}
```

Common error codes:
- `invalid_request` — malformed JSON or missing fields
- `missing_slug` — required path parameter missing
- `missing_project_slug` — gate check missing `project` query parameter
- `missing_container_name` — Docker route missing container name
- `project_not_found` — slug does not exist
- `container_not_found` — Docker container not found
- `docker_unavailable` — Docker socket not reachable
- `invalid_credentials` — wrong email/password
- `unauthorized` — missing or invalid JWT
- `user_not_found` — authenticated user no longer exists
- `missing_signature` / `invalid_signature` — webhook auth failure
- `paystack_error` — Paystack API call failed
- `internal_server_error` — unhandled server error
- `payment_required` — gate blocked the project (backend JSON paywall)
- `unknown_project` — unrecognized slug on gate check (fail-closed)

---

## Frontend Integration Notes

1. **Login flow:** Store the JWT token in memory or localStorage. Attach it as `Authorization: Bearer` to all admin API calls.

2. **Gate check (client-side):** If you are building a frontend that needs to check its own status, call `/api/gate/check?project={slug}` directly. If it returns 200, proceed. If 402, show the response body (HTML or JSON) to the user.

3. **Payment initialization:** Call `POST /api/admin/projects/{slug}/services/{serviceId}/payment/initialize` with the client's email. Redirect the user to the returned `paymentLink`. After payment, the webhook will activate the project automatically.

4. **Polling for status:** After a payment is completed, poll `/api/admin/projects/{slug}` or `/api/gate/check?project={slug}` every few seconds to see the status change from `blocked` to `active`. The webhook typically processes within 1-5 seconds.

5. **CORS:** Set `CORS_ALLOWED_ORIGINS` in `.env` to a comma-separated list of frontend origins (include the scheme), e.g. `https://gatekeeperd.mikesplore.me`. The API must be rebuilt and redeployed after changing this.

6. **Content types:** The resolved service's type controls the default blocked response: frontend services receive HTML paywalls, while backend/API services receive JSON. Requests accepting `text/html` receive the HTML paywall when available.
### POST /api/auth/logout
Revokes the current access JWT (`jti`) until its natural expiry, deletes the refresh token from the `gk_admin_refresh` cookie when present, and clears that cookie. Requires the current admin access token.

### POST /api/auth/2fa/setup

Requires an admin JWT. Generates a pending authenticator enrollment and returns the `otpauth://` URI, manual secret, and one-time recovery codes. The enrollment expires after 10 minutes.

### POST /api/auth/2fa/enable

Requires an admin JWT. Body: `{ "code": "123456" }`. Enables 2FA only after validating the pending enrollment code.

### POST /api/auth/2fa/verify

Accepts `{ "challengeToken": "...", "code": "123456" }` after password login when 2FA is enabled. The code may be a TOTP or unused recovery code.

### POST /api/auth/2fa/disable

Requires an admin JWT. Body: `{ "currentPassword": "...", "code": "123456" }`.

### POST /api/auth/2fa/recovery-codes/regenerate

Requires an admin JWT and the current password plus TOTP or recovery code. Returns a new one-time recovery-code batch and invalidates the previous batch.

### POST /api/auth/password
Changes the authenticated admin password. Requires `currentPassword` and a `newPassword` of at least 8 characters.
### GET /api/admin/metrics
Returns in-process operational counters for authenticated administrators, including gate checks, fail-open/closed events, and webhook processing outcomes. Counters reset when the process restarts.

`POST /api/admin/nginx/rollback/{slug}` restores the most recent backed-up nginx site configuration, validates it, and reloads nginx.

### Phase 4 operator endpoints

- `GET /api/admin/projects/{slug}/health` — aggregated project, container, nginx, certificate, and readiness status.
- `POST /api/admin/projects/bulk/block` and `/bulk/unblock` — apply access changes to multiple projects.
- `GET /api/admin/audit/export?action=...&actor=...` — filtered CSV audit export.
- `POST /api/admin/payment-events/{id}/replay` — replay a stored failed webhook through the idempotent payment handlers.
- nginx status responses include certificate expiry timestamp and remaining days when the certificate can be parsed.
### Unmatched routes

Unmatched API routes return JSON instead of a browser-generated error page:

```json
{
  "error": "route_not_found",
  "message": "No route matches GET /api/example",
  "requestId": "..."
}
```

Dashboard write operations are also available to authenticated administrators:

- `GET /api/admin/nginx/upstream-migration` reports whether each saved site can connect to an active production deployment. `POST /api/admin/nginx/upstream-migration/sites/{siteId}` safely converts the existing managed Nginx config to the stable deployment upstream and returns a conflict if there is no active production runtime or unambiguous published port.
- `PATCH /api/admin/dashboard/sites/{slug}` updates desired Site render fields and activates the generated configuration through nginx validation and reload.
- `DELETE /api/admin/dashboard/sites/{slug}` removes the Site record and its deployed nginx artifacts.
- Dashboard site responses include `siteId`, `upstreamKind`, the resolved `configFilename`, and `securityWarning`; production sites with payment gating disabled return an explicit warning. Disabling a production gate requires `confirmGateDisable: true` in the PATCH request, and successful changes are written to the audit log. The route requires `nginx.manage`. Available/enabled state is read from the managed Nginx config identified by its Gatekeeperd ownership markers. Upstream repair is available only for `DEPLOYMENT_MANAGED` sites.
- `DELETE /api/admin/dashboard/dead-configs/{filename}` requires `{"confirm":true}`, moves the orphaned file to a timestamped backup, removes its enabled link, and reloads nginx. If reload fails, the file and link are restored.
- Unmarked configs use the separate `/api/admin/nginx/manual-configs/{filename}` review, `/disable` and `DELETE` flow above; they are never removed through the orphan cleanup endpoint.
- `POST /api/admin/dashboard/customers` creates a customer using required `firstName` and `lastName` fields, plus optional `contactEmail` and `contactPhone`. Customer list/detail responses expose `firstName`, `lastName`, `contactEmail`, and `contactPhone`. A nonblank contact email is unique case-insensitively; attempts to reuse it return `409 customer_exists`.
- `PUT /api/admin/dashboard/customers/{id}` updates a customer's name and contact details. Customer project counts and ownership details include archived projects. `DELETE /api/admin/dashboard/customers/{id}` deletes a customer only when no active or archived projects are assigned; otherwise it returns `409 customer_has_projects`.
- Admin user create/update operations enforce case-insensitive email uniqueness and return `409 user_exists` when the email belongs to another user.
- `PATCH /api/admin/dashboard/projects/{id}` assigns or clears `customerId`.

Customer list/detail responses are commercial views: billing totals, `projectCount`, linked project summaries, and payment transactions. During additive rollout, legacy `siteCount` mirrors `projectCount` and legacy `health` is always empty; neither field contains site reconciliation or Docker runtime state.
