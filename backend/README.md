# PSP Hub backend

Java 21, Spring Boot, Spring GraphQL, Spring Data JDBC, PostgreSQL 17 and Flyway. The active API provides identity, organization workspaces, provider configuration and a SANDBOX merchant REST API. See the [merchant API contract and setup](MERCHANT_API.md). Merchant workers require explicit configuration and scoped grants.

## Database baseline

Migrations define an incompatible baseline for an **empty database**. An existing V1–V42 database cannot be upgraded with these files. `baseline-on-migrate` is disabled; validation and `clean-disabled` remain enabled. Do not run this baseline against an existing development or production database.

The migration owner creates schema objects, triggers and fixed-search-path authentication/RLS helpers. It must have the privileges required to create the restricted roles and execute these helpers across forced RLS (the local/test migration owner is `postgres`). Runtime uses `app_user` with NOSUPERUSER, NOCREATEROLE, NOCREATEDB, NOINHERIT and NOBYPASSRLS. Passwords are provisioned outside migrations.

The baseline seeds one sandbox platform entity, one disabled mock root account and empty USD/EUR books. It does not seed identities, platform role assignments, merchant funds, live accounts or service grants.

## Ownership and persistence

| Data | Partition |
| --- | --- |
| Provider catalog | Global integration metadata without credentials |
| Root provider accounts, credentials, pricing policies, books | Platform entity + environment |
| Merchant provider bindings, payments, refunds, routing, fee agreements, applied fees, idempotency | Organization + environment |
| Canonical ledger accounts | Platform book + currency; merchant liability/receivable accounts have organization attribution |
| Outbox, worker tasks, audit | Explicit ORGANIZATION or PLATFORM owner + environment |
| Notifications | Organization + environment + recipient |

Composite foreign keys bind operations to the correct organization, environment, root account, merchant binding and original payment currency. There are no personal wallets or shared prefunded customer wallets. `merchant_accounts` exposes only attributed merchant account metadata; tenants cannot read pooled platform accounts. Balanced journal posting and balance projections are implemented in the later ledger stage; this foundation does not move money.

Repositories require an existing transaction, derive their partition from `ExecutionContext`, and include it in SQL predicates. There is no unscoped financial `CrudRepository`. Payment, audit and notification cursors include their scope and resource. Idempotency is unique by `(organization_id, environment, operation, idempotency_key)`; completion also checks the request fingerprint.

`RlsConnection` installs actor, scope, environment, platform entity, permissions and authorization versions once per transaction. RLS rechecks active identity/membership versions or current service grants. Missing context returns no scoped rows. Platform user administration does not grant tenant access; platform ADMIN does not grant treasury access. Root credential table grants remain closed until the dedicated credential lifecycle is implemented.

Global authentication lookups use exact email/actor functions. Verification/reset tokens have no runtime table grants and are consumed atomically by purpose and expiry. Member directory lookup returns safe metadata for the authorized organization. WebAuthn public-key repositories retain explicit authentication-store grants; they provide no financial permissions.

## Worker contract

`worker_tasks` persists SAGA and OUTBOX delivery tasks, with scope, schema version, aggregate/event reference, service grant, correlation/causation, retry time, attempts, lease token and monotonically increasing fence. Outbox events are immutable; delivery state lives in tasks.

The separate `app_worker` queue role has narrow EXECUTE grants for task claims and merchant webhook claims/results. Webhook claims release only the leased recipient's immutable payload and encrypted signing key after checking the current scoped grant and assignment. It cannot read business or secret tables. A migration owner explicitly provisions `worker_assignments` and expiring `service_grants`. HTTP credentials cannot claim tasks or manage grants.

After claim, business access uses the lease's SERVICE `ExecutionContext` and the normal `app_user` transaction path. RLS checks grant scope, permission, version, revocation, expiry and organization lifecycle. Local writes complete/retry with the same token and fence in a short transaction. Network calls occur outside it. The opt-in merchant execution worker runs the existing payment/refund state machines; refund requests still require independent platform FINANCE approval and monetary reservation. Merchant webhook workers maintain separate recipient queues and never acknowledge a shared outbox event for another consumer.

Notification delivery uses a narrow function that checks the current service grant, event scope and active recipient, and deduplicates by event/recipient. Workers receive no inbox read permission or direct table INSERT grant.

## Running and checking

Configure the environment using the [root guide](../README.md). From the repository root:

```powershell
npm run api
npm run fmt
npm run check
npm run test:tenancy
```

The tests use only `payment_test` in the main PostgreSQL container (port from `POSTGRES_PORT`, default 5432) and `application-access-test.yaml`, which imports credentials from the root `.env`. Their owner connections provision fixtures; application requests and repository SQL use `app_user`. Queue tests use `app_worker`. Clean builds remove obsolete classes from the replaced financial model. GraphQL codegen runs as part of the frontend build; generated files are not edited by hand.
