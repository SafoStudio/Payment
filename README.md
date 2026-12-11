# PSP Hub

PSP Hub combines a multi-tenant merchant workspace, platform-owned PSP connections and a SANDBOX Merchant API. It supports payment routing, partial refunds, signed webhooks, settlement, payouts and reconciliation. Four fictitious PSPs let developers exercise these flows over HTTP. Platform Finance can use optional local AI diagnostics to review a SANDBOX payment or reconciliation case.

| Path | Purpose |
| --- | --- |
| [Backend](backend/README.md) and [architecture](backend/ARCHITECTURE.md) | Java 21, Spring Boot, GraphQL, PostgreSQL and Flyway. Architecture diagrams cover ownership and data flows. |
| [Client](client/README.md) | Angular, urql, account workspaces and platform operations in English and Ukrainian. |
| [Merchant API](backend/MERCHANT_API.md) | Merchant setup, requests, callbacks and demo. |
| [Mock PSP simulator](mock-providers/README.md) | Fictitious providers, hosted checkout and independent operation state. |
| [Operations](ops/README.md) | Staging, observability, key rotation, backup and recovery. |

## Run the independent application in Docker

The [application Compose file](docker-compose.app.yml) starts the separate Docker project **payment-app**. It builds the backend, frontend, migration and simulator images. The project has its own PostgreSQL database `payment_app`, pgAdmin, simulator state, local mail, Ollama model storage and credentials. Its database is reachable on the application network and through its own pgAdmin. The first startup applies the migrations and downloads the diagnostic model.

Copy [.env.app.example](.env.app.example) to `.env.app`. Set each password, the simulator admin key and an independent 32-byte Base64 provider encryption key. You can generate an encryption key in PowerShell using the command below.

```powershell
$providerKey = [byte[]]::new(32)
$generator = [System.Security.Cryptography.RandomNumberGenerator]::Create()
$generator.GetBytes($providerKey)
$generator.Dispose()
[Convert]::ToBase64String($providerKey)
```

From the repository root:

```powershell
docker compose --env-file .env.app -f docker-compose.app.yml up -d --build
docker compose --env-file .env.app -f docker-compose.app.yml ps
```

| Address | Purpose |
| --- | --- |
| `http://localhost:8088` | Built web application and same-origin API. Use this hostname for passkeys and local email links. |
| `http://localhost:5051` | App pgAdmin. Select **Payment App DB** and use the app database admin password. |
| `http://127.0.0.1:18091` | App mock PSP API and hosted checkout. |

Set `APP_WEB_PORT`, `APP_PGADMIN_PORT` and `APP_SIMULATOR_PORT` in `.env.app` to change these ports. Ollama uses the private diagnostics network. Workers start disabled and require API-side configuration, scoped grants and queue assignments. The SANDBOX seed contains a disabled mock account and empty USD/EUR books. Register and verify users, assign the required roles, and configure the mock connection before exercising financial flows.

The optional [centralized logging overlay](ops/README.md#centralized-support-logs) collects the API, web proxy and simulator logs for support investigations.

Copy local verification, recovery and invitation messages after they are generated. Stop the app stack with its named volumes retained.

```powershell
docker compose --env-file .env.app -f docker-compose.app.yml cp api:/app/target/local-mail ./target
docker compose --env-file .env.app -f docker-compose.app.yml down
```

## Local setup

For manual development use JDK 21, Docker Compose and Node.js 24.15.0 or later in the 24.x line. The client declares npm 11.12.1. The [development Compose file](docker-compose.yml) starts the **payment** project with its existing PostgreSQL and pgAdmin volumes.

Copy [.env.example](.env.example) to `.env` if it is missing. Set your local passwords, keep `POSTGRES_APP_USER=app_user`, and set `PROVIDER_CREDENTIALS_KEY` to a 32-byte Base64 value. If the PostgreSQL volume already exists, use its configured database and credentials.

```powershell
docker compose up -d --wait
```

A fresh PostgreSQL volume initializes `app_user`, `app_worker` and `payment_test` automatically. An existing volume can use the bootstrap command in [Checks](#checks) to create missing roles and the test database. Start the API from the root in a separate terminal. The local profile with local delivery writes email messages to `backend/target/local-mail`.

```powershell
$env:SPRING_PROFILES_ACTIVE = 'local'
$env:PAYMENT_IDENTITY_DELIVERY = 'local'
npm run api
```

In another terminal:

```powershell
npm ci --prefix client
npm run web
```

| Address | Purpose |
| --- | --- |
| `http://localhost:4200` | Angular development application. Its proxy forwards same-origin requests to the API. |
| `http://localhost:8080/graphql` | Development GraphQL endpoint. |
| `http://localhost:5050` | Development pgAdmin. Connect to host `postgres` on port `5432`. |

To add Ollama to the development Docker group, use `docker compose --profile diagnostics up -d ollama`. It keeps a separate model volume and is accessible inside the development diagnostics network. The packaged API and its Ollama already share their own diagnostics network.

## Checks

| Command | Purpose |
| --- | --- |
| `npm run fmt` | Format Java and other supported sources. |
| `npm run check` | Check formatting and lint, generate GraphQL artifacts and build the apps. |
| `npm run test:access` | Run execution-context and organization access tests. |
| `npm run test:tenancy` | Run tenant, payment, provider, ledger, treasury and worker tests. |
| `npm --prefix client test -- --watch=false` | Run the Angular tests. |
| `npm run mock:providers`, `npm run demo:providers` | Start the manual simulator and exercise its HTTP contract. |
| `npm run help` | List development commands. |

The backend integration suites use `payment_test` in the development PostgreSQL container, separate from the database for manual development and from `payment_app`. For older development volumes, initialize missing roles and the test database before running the suites.

```powershell
docker compose exec postgres sh /docker-entrypoint-initdb.d/init-test-db.sh
npm run test:tenancy
```

Build outputs, local mail and diagnostic logs live under ignored directories. Flyway validates the current migration history before upgrading an existing database. Use a fresh database for the earlier personal-wallet schema.
