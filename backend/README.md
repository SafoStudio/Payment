# PSP Hub backend

The Java 21 and Spring Boot backend serves organization workspaces and platform operations through GraphQL. Spring Security handles browser sign-in and passkeys over HTTP. Stores use the scoped SANDBOX Merchant API. PostgreSQL persists the operation state, canonical ledger, queue and audit.

- [Architecture and data flows](ARCHITECTURE.md) covers ownership, execution, settlement, webhooks and diagnostics with diagrams.
- [Merchant API](MERCHANT_API.md) and [OpenAPI](merchant-api.openapi.yaml) cover API keys, idempotency, payments, refunds and outgoing webhooks.
- [Operations guide](../ops/README.md) covers staging, metrics, key rotation and recovery.
- [Root setup](../README.md) covers manual development and the independent Docker application.

## Capabilities

| Area | Backend behavior |
| --- | --- |
| Identity and organizations | Passwords and passkeys, email verification and recovery, memberships, invitations and separate platform roles. |
| Provider integration | Platform accounts, encrypted credentials, tenant bindings, capability checks, routing and SANDBOX mock PSP adapters. |
| Payments and refunds | Durable commands, provider status recovery, guarded SALE failover, partial refunds, independent approval and ledger posting. |
| Treasury | Authenticated settlement reports, reconciliation, approved payouts, holds and accounting repair. |
| Operations | Scoped audit, support grants, sales holds, internal metrics, signed webhook delivery and optional AI diagnostics for Platform Finance. |

Merchant and treasury workers require explicit enablement, a scoped service grant, a queue assignment and queue credentials. Mock PSP callbacks have their own switch. The SANDBOX seed contains a platform entity, a disabled mock root account and empty USD/EUR books. Provision users, role assignments, verified connections and service grants before running a financial scenario.

## Database and development

[Flyway migrations](src/main/resources/db/migration/) create the current PostgreSQL 17 schema or upgrade a database already using this migration history. The earlier personal-wallet schema requires a fresh database. Flyway validates applied migrations and has clean disabled.

The migration connection owns schema changes. The application runs as `app_user` with PostgreSQL row-level security. The `app_worker` role uses limited task claim and delivery functions. The [operations guide](../ops/README.md) covers deployment roles and credentials.

From the repository root, after preparing the development environment:

```powershell
npm run api
npm run fmt:api
npm run test:tenancy
```

The access and tenancy suites connect to `payment_test` using [application-access-test.yaml](src/test/resources/application-access-test.yaml). Fixture setup uses a migration-owner connection, business requests use `app_user`, and queue tests exercise `app_worker`. Frontend code generation reads the checked-in [GraphQL SDL](src/main/resources/graphql/).

## Organization notification delivery

Set `NOTIFICATION_WORKER_ENABLED=true`, `NOTIFICATION_SERVICE_ID` and `MERCHANT_WORKER_PASSWORD` on the API process. Assign the service ID to the `app_worker` login in `worker_assignments` and provision an unexpired `ORGANIZATION` service grant with `org:notification:deliver` for each intended organization and environment.

Migration V47 queues existing organization outbox events and queues subsequent events in the producer transaction. The versioned matrix in `notification_templates` defines the localization key, fixed English fallback and eligible roles. Version 1 reads zero payload fields. Capture confirmations and refund requests reach owners, admins and finance members. Membership changes reach owners and admins. API key revocations reach owners. Membership and key events reference the originating audit record.

With `PAYMENT_OPERATIONS_METRICS_ENABLED=true`, the operations snapshot includes `notification_lag_seconds` (age of the oldest pending event), `notification_failures`, `notification_ignored` and `notification_dead`. The migration owner can inspect `notification_dispatch` by event ID and join to `outbox_events.correlation_id`. Transient failures retry after 1, 2, 4, 8 and 16 seconds. The sixth failure or a delivery content conflict marks the job dead. After resolving the cause, the migration owner can requeue that event by setting its state to `PENDING`, failures to zero and next attempt to the current time.

## Routing revisions and worker recovery demo

On the provider connections screen, edit rule priorities or enablement and save a routing draft. Simulation compares its saved base and proposal on up to 200 recent automatically routed payments from the same organization and environment (100 in the UI). Both choices use current binding eligibility. Explicitly bound payments are excluded. Provider shares use the entire sample as their denominator, including payments without a route.

Publishing applies the changes in one transaction. A concurrent rule edit invalidates a pending draft. Rollback restores the previous rules as a new revision and requires the selected publication to still be active. Payment route lookup exposes the configuration generation captured at admission for new automatically routed payments. Existing payment snapshots keep their original content.

From the repository root, run the two integration scenarios against the configured local `payment_test` database:

```powershell
npm run demo:routing
```

The command builds the mock PSP and verifies simulation, publication and rollback. The recovery scenario starts a worker in a separate JVM, triggers a real HTTP timeout after the PSP accepts the sale, and terminates that worker before it persists the result. The fixture advances its lease expiry and runs recovery from the test JVM. It redelivers the signed provider event and checks the final payment status, provider submission count, remote operation count and capture journal count.
