# Gatekeeperd

Gatekeeperd controls access to client applications based on payment status. Nginx or
Traefik checks Gatekeeperd before forwarding traffic; successful Paystack payments
restore access. The admin dashboard is maintained in the separate
`gatekeeperd-frontend` repository.

## First VPS install

This is a runtime provisioner, not a complete data-service installer: create and
secure PostgreSQL and Redis first, and verify both are reachable from the VPS. The
script preserves those external data services and does not install or initialize them.
The VPS also needs an application
environment file with their connection details and the required JWT/payment settings.
The setup script provisions the Gatekeeperd runtime, Java, Docker, Nginx, TLS, systemd,
downloads the successful CI artifact, checks application readiness, and performs the
first blue/green deployment. It preserves PostgreSQL/Redis data, the supplied app env
file, existing Nginx configuration, and TLS certificates. It does not pull a source
checkout.

On the VPS, create `/etc/gatekeeperd/gatekeeperd.env` and set at least:

```text
DB_URL=jdbc:postgresql://DATABASE_HOST:5432/DATABASE_NAME
DB_USER=DATABASE_USER
DB_PASSWORD=DATABASE_PASSWORD
REDIS_HOST=REDIS_HOST
REDIS_PORT=6379
JWT_SECRET=REPLACE_WITH_A_LONG_RANDOM_SECRET
ADMIN_EMAIL=admin@example.com
ADMIN_PASSWORD=REPLACE_WITH_A_STRONG_PASSWORD
```

Add the Paystack and Scribed settings required by your installation. The setup script
sets the public URL and production Nginx settings from the hostname. Keep this file
secret and never commit it. PostgreSQL and Redis may be on this VPS or managed elsewhere.

Authenticate `gh` on the VPS with permission to read Actions artifacts, then run:

```bash
gh auth login
curl -fsSLo prepare-vps.sh https://raw.githubusercontent.com/mikesplore/gatekeeperd/main/scripts/prepare-vps.sh
chmod +x prepare-vps.sh
./prepare-vps.sh --domain api.example.com --reset-runtime
```

The script uses `SUPPORT_CONTACT_EMAIL` or `ADMIN_EMAIL` for the TLS contact. If the
public URL is already in the env file, `--domain` can be omitted.

For an existing installation that must be cleared and rebuilt, add
`--reset-runtime`. It removes the old Gatekeeperd runtime, systemd units, deploy
settings, managed Nginx site/upstream files, the dedicated Gatekeeperd TLS
certificate, and other files under `/etc/gatekeeperd`, preserving only
`/etc/gatekeeperd/gatekeeperd.env`. Shared TLS certificates and PostgreSQL/Redis data
are preserved. The script then recreates the service and Nginx setup. This causes
downtime during the reset and requires DNS to point at the VPS for a dedicated TLS
certificate to be issued again.
Use `--help` for options. Do not run the preparation script as an upgrade tool.

## Upgrade an existing VPS

For a server that already runs Gatekeeperd, use the CI deploy script with host
preflight. **`--check` does not restart the app or change traffic**; it verifies Java,
`gh`, nginx, env files, and creates missing deploy-owned paths. A normal **`deploy.sh`**
run performs blue/green cutover.

1. Merge to `main` and wait until the GitHub **`build`** workflow succeeds (the
   downloaded artifact must include the current deploy tooling).
2. On the VPS, install scripts under `/opt/gatekeeperd` (copy from your machine, clone
   once, or `curl` from `main` after the release is merged). Full commands:
   [staging deployment — upgrade an existing VPS](docs/staging-deployment.md#upgrade-an-existing-vps).
3. `sudo /opt/gatekeeperd/deploy.sh --check` — fix anything reported (often
   `DEPLOY_GATEWAY_URL` in `/etc/gatekeeperd/deploy.env`).
4. `sudo /opt/gatekeeperd/deploy.sh` — downloads the JAR and blue/green deploys. After
   host deployment tooling and the auto-deploy service are installed, you can instead
   use **Settings → Profile → Deployments → Deploy latest now** in the admin UI.

Ongoing upgrades after that: `sudo /opt/gatekeeperd/deploy.sh` (or the auto-deploy
timer). Details: [staging and VPS deployment](docs/staging-deployment.md).

If setup stops at readiness, the script prints the health response and the command to
inspect the bootstrap journal. Resolve the reported database, Redis, migration, or
configuration issue before retrying.

## Local development

Install Java 21 and provide reachable PostgreSQL and Redis instances (the repository
does not include a compose stack). Create a database and user, then copy `.env.example`
to `.env` and set `DB_URL`, `DB_USER`, `DB_PASSWORD`, `REDIS_HOST`, `GATEKEEPERD_SELF_DOMAIN`,
`JWT_SECRET`, `ADMIN_EMAIL`, and `ADMIN_PASSWORD` for your local services. The first
server startup applies pending Flyway migrations and seeds the initial admin only when
the `users` table is empty. When running Redis in a container, remember that `redis`
is only a valid host from containers on the same network; use `localhost` or the
reachable service address when running Gradle directly on your machine.

Then run:

```bash
./gradlew run
```

To build and smoke-test the deployment JAR locally, run `./gradlew test buildFatJar`
and then `./scripts/deploy-local.sh`. It listens on port `18081`, waits for
`/api/health/ready`, and logs to `build/deploy-local.log`.

## Documentation

- [Documentation index and product model](docs/README.md)
- [Backend system guide](docs/backend-system-guide.md)
- [Staging and VPS deployment](docs/staging-deployment.md)
- [API reference](docs/API.md)
- [Nginx client gating](docs/nginx-client-gating.md)
- [Nginx reverse proxy](docs/nginx-reverse-proxy.md)
