# PSP Hub

PSP Hub provides organization workspaces, platform-owned PSP accounts and isolated merchant operations. The application includes identity/member administration, a SANDBOX merchant API with scoped keys, payment/refund requests and signed outgoing webhooks. Execution and delivery workers require explicit scoped provisioning. See the [merchant API contract and local demo](backend/MERCHANT_API.md).

The database has a new incompatible baseline for empty databases, with organization/environment isolation, platform accounts/books, scoped repositories and RLS. Existing V1–V42 databases are not migration targets. The seed contains a disabled sandbox mock account and empty books; no funds or production identities.

## Repository layout

| Path | Purpose |
| --- | --- |
| [backend/](backend/README.md) | Java 21, Spring Boot 4.0.6, Spring GraphQL, Spring Data JDBC, and Flyway. The backend guide covers architecture, database relationships, and data flows. |
| [ops/](ops/README.md) | Staging deployment, operations, query measurements, and backup and recovery. |
| [client/](client/README.md) | Angular 22, TypeScript, urql, and GraphQL Code Generator. The frontend guide covers routes, sessions, generated types, and builds. |
| [mock-providers/](mock-providers/README.md) | Separate local HTTP simulator with four fictitious PSPs, persistent operations, partial refunds, hosted checkout and signed callbacks. No external PSP account or PostgreSQL is needed for this module. |
| [docker-compose.yml](docker-compose.yml) | PostgreSQL 17 and pgAdmin 8 for local development. |
| [pom.xml](pom.xml) | Parent Maven POM with the `backend` and `mock-providers` modules. |
| [.env.example](.env.example) | Local configuration template for PostgreSQL, pgAdmin, and provider credential encryption. |

## Local setup

Install JDK 21, Docker with Compose, a compatible Node.js version such as 24.15.0 or later in the 24.x line, and npm. The client declares npm 11.12.1. The commands below use PowerShell.

### 1. Configure the environment

From the repository root, create `.env` if it does not already exist.

```powershell
if (-not (Test-Path .env)) { Copy-Item .env.example .env }
```

Set your local passwords and keep `POSTGRES_APP_USER=app_user`. Set `PROVIDER_CREDENTIALS_KEY` to a Base64 string containing 32 random bytes. The following commands print a value to put in `.env`.

```powershell
$providerKeyBytes = [byte[]]::new(32)
$providerKeyGenerator = [System.Security.Cryptography.RandomNumberGenerator]::Create()
$providerKeyGenerator.GetBytes($providerKeyBytes)
$providerKeyGenerator.Dispose()
[Convert]::ToBase64String($providerKeyBytes)
```

### 2. Start PostgreSQL and set the application password

```powershell
docker compose up -d --wait
docker compose exec postgres psql -U postgres -d payment_db
```

Substitute your `POSTGRES_USER` and `POSTGRES_DB` values if you changed them in `.env`. In `psql`, run the commands below for a fresh database. If the role already exists, start with `\password`. Enter the value of `POSTGRES_APP_PASSWORD` when prompted.

```sql
CREATE ROLE app_user NOSUPERUSER NOBYPASSRLS NOINHERIT LOGIN;
\password app_user
\q
```

Flyway creates the tables and grants privileges to the application role when the backend starts. Compose keeps PostgreSQL data in a named volume. The PostgreSQL image uses `POSTGRES_USER`, `POSTGRES_PASSWORD`, and `POSTGRES_DB` when it first initializes the volume. For an existing volume, use the credentials and database name already configured in PostgreSQL.

### 3. Start the API and frontend

In the first terminal, run the backend from the repository root. Spring imports `../.env` relative to the `backend/` working directory. On Linux and macOS, use `./mvnw` in place of `.\mvnw.cmd`.

```powershell
cd backend
.\mvnw.cmd spring-boot:run
```

In a second terminal, start the frontend from the repository root.

```powershell
cd client
npm ci
npm start
```

| Address | Purpose |
| --- | --- |
| `http://localhost:4200` | Web application. Register, verify your email, then create an organization or accept an invitation. |
| `http://localhost:8080/graphql` | GraphQL API. The frontend accesses it through the Angular dev proxy. |
| `http://localhost:8080/graphiql` | Interactive GraphQL editor. Protected operations require an authenticated session and the relevant permissions. |
| `http://localhost:5050` | pgAdmin with the default `PGADMIN_PORT`. From pgAdmin, connect to PostgreSQL at host `postgres` and port `5432`. |

Press Ctrl+C in each terminal to stop the API and frontend. Run `docker compose down` from the root to stop Compose services and keep the named volumes.

## Quick commands

Run from the repository root; Node.js and JDK 21 must be installed. First run `npm run setup` to install frontend dependencies.

| Command | Action |
| --- | --- |
| `npm run api` / `npm run web` | Start the backend / frontend in separate terminals. |
| `npm run mock:providers` | Start Atlas Cards, River Bank, Orbit Wallet and Summit Pay simulators on loopback port 18090. |
| `npm run demo:providers` | Provision fictitious simulator accounts and demonstrate payments, partial refunds and hosted checkout; save local demo artifacts under ignored target/. |
| `npm run test:providers` | Run isolated simulator persistence, idempotency, refund and HTTP delivery tests without PostgreSQL. |
| `npm run lint` | Check Java, TypeScript and Angular templates. |
| `npm run lint:fix` | Apply safe lint fixes and formatting, then check both apps. |
| `npm run fmt` | Format Java and supported project sources/configuration. |
| `npm run fmt:check` | Check formatting without changing source files. |
| `npm run check` | Check formatting, lint and production builds; no database or tests. |
| `npm run test:access` | Run organization authorization and context tests against payment_test in local PostgreSQL. |
| `npm run test:tenancy` | Run authorization, schema, repository and worker isolation tests against payment_test in local PostgreSQL. |
| `npm run help` | Show all commands, including per-app variants. |

Backend equivalents from `backend/`: `.\mvnw.cmd checkstyle:check`, `.\mvnw.cmd spotless:check`, `.\mvnw.cmd spotless:apply`. Frontend equivalents from `client/`: `npm run lint`, `npm run lint:fix`, `npm run format:check`, `npm run format`. On Linux/macOS use `./mvnw`.

Maven checks Java formatting and lint during `validate`; frontend builds run codegen, ESLint and Prettier checks. Check commands never apply source fixes automatically. Generated GraphQL code, build outputs and local working notes/reports are excluded from formatting/linting. SQL migrations are not formatted.

The access and tenancy suites use a separate `payment_test` database inside the main `payment-postgres` container, on `POSTGRES_PORT` (5432 by default). Development data stays in `POSTGRES_DB`. Both databases persist in the same named volume.

```powershell
docker compose up -d --wait
# Required once for an existing PostgreSQL volume; new volumes initialize automatically.
docker compose exec postgres sh /docker-entrypoint-initdb.d/init-test-db.sh
npm run test:tenancy
```

Test configuration imports the root `.env` for the port and passwords, but always connects to `payment_test`. Flyway and fixture connections use `POSTGRES_USER` / `POSTGRES_PASSWORD`; application requests use `app_user` with `POSTGRES_APP_PASSWORD`. The initialization script also configures `app_worker` with that password for queue tests.

When replacing an incompatible test baseline, recreate only `payment_test`; keep the development database and volume. Stopping Compose preserves both databases. `test:access` selects the identity/context suite; `test:tenancy` also checks repositories, composite foreign keys, RLS, scoped idempotency, recipient isolation, worker grants and fencing. Test/build commands clean obsolete compiled classes before compilation.
