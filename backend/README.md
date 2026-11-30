# Payment Platform Backend

The Java 21 and Spring Boot 4.0.6 backend processes payments and refunds, records movements of funds, and exposes a GraphQL API for the Angular frontend. Spring Data JDBC connects to PostgreSQL 17. Flyway manages the schema, seed data, and database access policies.

## Running and building

Set up PostgreSQL, the `app_user` role, and the root `.env` using the [root setup guide](../README.md#local-setup). From `backend/`, run the following PowerShell commands. On Linux and macOS, use `./mvnw` in place of `.\mvnw.cmd`.

```powershell
.\mvnw.cmd spring-boot:run
# Run tests
.\mvnw.cmd test
# Build the JAR
.\mvnw.cmd package
```

`PaymentApplicationTests` loads the full Spring application context and requires a reachable PostgreSQL instance and valid application settings. Maven writes build outputs to `target/`. Keep `backend/` as the working directory when running the JAR with settings from the root `.env`.

### Configuration

| Setting | Purpose |
| --- | --- |
| `POSTGRES_PORT`, `POSTGRES_DB` | PostgreSQL host port and database name. |
| `POSTGRES_USER`, `POSTGRES_PASSWORD` | Flyway connection credentials for migrations. |
| `POSTGRES_APP_USER`, `POSTGRES_APP_PASSWORD` | Credentials for the restricted application role. Migrations use the fixed role name `app_user`. |
| `PROVIDER_CREDENTIALS_KEY` | Provider credential encryption key, encoded as 32 bytes in Base64. |
| `payment.idempotency.ttl`, `payment.idempotency.cleanup-interval` | Key retention and cleanup interval. Defaults to 24 hours and 1 hour. |
| `payment.outbox.poll-interval` | Outbox polling interval. Defaults to 2 seconds. |
| `payment.saga.timeout`, `payment.saga.poll-interval`, `payment.saga.batch-size` | Deadline from enqueue, polling interval, and maximum steps per poll. Defaults to 2 minutes, 1 second, and 50 steps. |

[application.yaml](src/main/resources/application.yaml) also defines API port 8080, system wallets, and the maximum transaction amount. Logs go to the console and to `logs/payment.log` relative to the working directory. Review GraphiQL, detailed error responses, logging, and WebAuthn settings before using this configuration outside local development.

## Architecture

A single Spring Boot process hosts the domain modules. Within a module, `api` handles incoming requests, `service` coordinates business operations, `domain` defines entities and state transitions, and `repository` handles persistence. DTOs and GraphQL input types define the API boundary. The GraphQL contract is organized by domain in [src/main/resources/graphql/](src/main/resources/graphql/).

| Package | Responsibility |
| --- | --- |
| `payment`, `refund` | Payment and refund lifecycles, provider calls, and links to ledger transactions. |
| `wallet`, `ledger.transaction`, `ledger.balance` | Wallets, movements of funds, adjustments, and balance history. |
| `fee` | Fee calculation rules and records of applied fees. |
| `provider`, `routing` | Adapter registry, provider capabilities, encrypted credentials, and provider selection. |
| `saga` | Durable queue, step scheduling, retry and timeout policy. Payments and refunds implement the handler contract in their own modules. |
| `ledger.idempotency`, `ledger.outbox` | Request deduplication and the PostgreSQL event queue. |
| `ledger.audit`, `notification` | Audit logs and user notifications. |
| `user`, `shared` | Users, roles, authentication, row-level security integration, and shared API components. |

### Module boundaries

The following dependencies cover the main business flows. Arrows point from the caller to the module that owns the operation.

```mermaid
flowchart LR
    Refunds --> Payments
    Payments --> Routing
    Routing --> Providers
    Payments --> Providers
    Refunds --> Providers
    Payments --> Saga
    Refunds --> Saga
    Payments --> Ledger
    Refunds --> Ledger
    Ledger --> Wallets
    Ledger --> Fees
    Ledger --> BalanceHistory
    Ledger --> Audit
    Ledger --> Idempotency
    Payments --> Outbox
    Refunds --> Outbox
    Audit --> Outbox
    Notifications --> Outbox
    Notifications --> Wallets
    Users --> Wallets
```

- Each module owns its repositories. Ledger operations use the wallet, balance history, and audit services while retaining the transaction that posts the ledger entry.
- The saga worker and outbox publisher dispatch through handler contracts. Payment, refund, audit, and notification handlers are registered by Spring from their respective modules.
- Routing reads provider capabilities through the provider module. Provider operations own adapter invocation and credential preparation. PostgreSQL enforces deletion restrictions on payment and refund references and cascades provider-owned capability, credential, and routing records.
- The wallet module owns wallet operations and declares the owner lookup contract. The user module implements it and owns registration, authentication, and the GraphQL resolver for a user's wallets.

`ModuleBoundariesTest` checks the Java source import graph for cycles and cross-module repository imports. The modules share a PostgreSQL schema and participate in local JDBC transactions where a business operation must commit atomically.

```mermaid
flowchart LR
    SPA["Angular SPA"] --> GQL["Spring GraphQL"]
    SPA --> AUTH["Spring Security and HTTP endpoints"]
    AUTH --> GQL
    GQL --> APP["Domain services"]
    APP --> ROUTING["Routing and provider adapters"]
    APP --> LEDGER["Ledger"]
    APP --> JDBC["Spring Data JDBC and RLS DataSource"]
    WORKER["SagaWorker"] --> APP
    WORKER --> JDBC
    LEDGER --> JDBC
    AUTH --> JDBC
    JDBC --> DB[("PostgreSQL")]
    FLYWAY["Flyway"] --> DB
    JOB["OutboxPublisher"] --> JDBC
    JOB --> HANDLERS["Audit and notification handlers"]
    HANDLERS --> JDBC
```

## API and access control

- The API accepts requests at `POST /graphql`, and GraphiQL is available at `/graphiql`. Operations include `me`, `payments`, `transactions`, `refunds`, `createPayment`, `processPayment`, `cancelPayment`, `createRefund`, `processRefund`, and `adjustBalance`.
- Payment, refund, and transaction lists accept filters and the `limit` and `after` parameters. While `hasMore` is true, pass the returned `nextCursor` as `after` to request the next page.
- `POST /auth/register` creates an account with the `MERCHANT` role. `POST /auth/login` starts an HTTP session and `POST /auth/logout` ends it.
- WebAuthn uses `/webauthn/register/options`, `/webauthn/register`, `/webauthn/authenticate/options`, and `/login/webauthn`. `POST /auth/passkey-enrolled` records that setup is complete. The current user's passkeys are available through `GET /webauthn/credentials`, and `DELETE /webauthn/credentials/{credentialId}` removes a passkey.
- Spring Security enforces method-level permissions. For application SQL, `RlsConnection` adds the user ID and role codes to the transaction context. PostgreSQL row-level security policies use that context to control access to rows. Background jobs use a system context where required.

The following query returns the current user and their permissions from an authenticated session.

```graphql
query CurrentUser {
  me {
    id
    roles
    permissions
  }
}
```

## Database

The [Flyway migrations](src/main/resources/db/migration/) define the authoritative schema. The ER diagrams show foreign keys. The table below also describes associations maintained through IDs without foreign key constraints.

### Payments and ledger

```mermaid
erDiagram
    users o|--o{ wallets : user_id
    wallets ||--o{ transactions : debit_wallet_id
    wallets ||--o{ transactions : credit_wallet_id
    wallets ||--o{ payments : wallet_id
    wallets ||--o{ payments : target_wallet_id
    transactions o|--o{ payments : transaction_id
    payments ||--o{ refunds : payment_id
    transactions o|--o{ refunds : transaction_id
    transactions ||--o{ refunds : original_transaction_id
    transactions o|--o{ refunds : refund_transaction_id
    wallets ||--o{ balance_history : wallet_id
    transactions ||--o{ balance_history : transaction_id
    transactions ||--o{ fees : transaction_id
    wallets ||--o{ fees : from_wallet_id
    wallets ||--o{ fees : to_wallet_id
    wallets o|--o{ fee_rules : from_wallet_id
    wallets o|--o{ fee_rules : to_wallet_id
    wallets o|--o{ notifications : wallet_id
    providers o|--o{ payments : provider_id
    providers o|--o{ refunds : provider_id
```

Core ledger tables use PostgreSQL `NUMERIC(19,4)` for monetary values, represented as `BigDecimal` in Java. `wallets` stores current balances. `transactions` links the debit and credit wallets, and `balance_history` records balance changes for each transaction. `payments` and `refunds` store business operation states, references to ledger records, and provider data.

### Access and provider integrations

```mermaid
erDiagram
    users ||--o{ user_roles : user_id
    roles ||--o{ user_roles : role_id
    roles ||--o{ role_permissions : role_id
    permissions ||--o{ role_permissions : permission_id
    user_entities ||--o{ user_credentials : user_entity_user_id
    providers ||--o{ provider_capabilities : provider_id
    providers ||--o{ provider_credentials : provider_id
    providers ||--o{ routing_rules : provider_id
```

| Table or columns | Purpose |
| --- | --- |
| `idempotency_keys` | Stores the key, operation type, request fingerprint, status, result, and expiration time. |
| `outbox_events` | Stores the event type, aggregate ID, payload, and delivery status. |
| `audit_log.outbox_event_id`, `notifications.outbox_event_id` | Link records to the event that produced them. Unique indexes prevent duplicate records. |
| `saga_instances` | Stores the aggregate ID, step, next attempt, timeout, and diagnostic snapshot. New payments and refunds use `PAYMENT_ASYNC` and `REFUND_ASYNC`. |
| `transactions.reference_type`, `reference_id` | Identify the associated operation, such as a payment or refund. |
| `exchange_rates` | Stores currency exchange rates and was introduced in migration V3. |

## Data flows

### Creating a payment

```mermaid
sequenceDiagram
    actor UI as Client
    participant G as GraphQL
    participant P as PaymentService
    participant W as SagaWorker
    participant A as Provider adapter
    participant L as TransferService
    participant D as PostgreSQL
    UI->>G: createPayment with an idempotency key
    G->>P: Create or replay the request
    P->>D: Commit the pending payment, saga, and idempotency key
    G-->>UI: Payment ID and current status
    W->>D: Claim saga step and commit the selected provider
    W->>A: Authorize using the payment ID
    alt Provider approved the payment
        W->>D: Commit the provider result and queue the ledger step
        W->>L: Post the transfer
        L->>D: Commit ledger, payment, saga, and outbox changes
    else Provider unavailable or authorization declined
        W->>D: Record failure and append an outbox event
    end
    UI->>G: Query payment status by ID
```

`createPayment` returns `PENDING` for a new payment. The worker moves it to `PROCESSING` when it selects a provider. The existing `processPayment` mutation returns the current state. A payment can be cancelled while it is pending. The worker and cancellation lock the payment row to serialize that decision.

Each worker transaction claims one saga using `FOR UPDATE SKIP LOCKED`. The worker commits provider selection, the provider result, and ledger posting as separate steps. A failed step rolls back to a savepoint, so the worker can record a retry or terminal state while it still holds the saga lock. Runtime failures are retried with backoff up to five attempts per step. Provider declines and business validation failures are terminal. Migration V40 queues legacy pending payments and preserves explicit approval for pending refunds.

Ledger retries reuse the persisted provider result. If a worker stops after calling the provider but before saving the response, it can repeat the call with the same operation ID. The bundled mock adapters return stable references for that ID. A real adapter must pass it through to the provider as an idempotency key. A terminal ledger failure after approval is recorded as `LEDGER_FAILED` with the provider reference available for reconciliation.

### Mock providers and integration setup

Migration V41 consolidates the catalog onto the `mock` adapter while retaining the existing provider IDs, credentials, scenarios, and status settings. The default catalog has three provider records. Each goes through the same adapter implementation, and the registry still accepts the legacy keys `mock-card`, `mock-bank`, and `mock-wallet`.

| Provider code | Method | Seeded currencies | Inclusive amount limits |
| --- | --- | --- | --- |
| `mock-card` | `CARD` | EUR, USD | 1.00–10,000.00 |
| `mock-bank` | `BANK_TRANSFER` | EUR, USD | 10.00–100,000.00 |
| `mock-wallet` | `WALLET` | EUR, USD | 1.00–5,000.00 |

Mock configuration accepts `{"behavior":"SUCCESS"}`, `DECLINE`, `TIMEOUT`, or `MALFORMED`. An empty configuration defaults to success. An invalid configuration yields `MALFORMED_CONFIG`. References are deterministic for a given operation ID. Provider approval and ledger posting are separate steps. A successful demo payment needs a funded source wallet and a destination wallet in the payment currency. The seeded system wallets start at zero. Use `payment.system.customer-wallets` and `payment.system.fee-wallets` for currency-specific wallet IDs.

To connect a provider that returns synchronous approval or decline:

1. Register a Spring bean that implements [ProviderAdapter](src/main/java/com/safostudio/payment/provider/adapter/ProviderAdapter.java) with a unique key. Use `operationId` as the provider idempotency key. A refund also carries `paymentReference`, the reference recorded on the original payment.
2. Create a separate provider record in the admin UI. The adapter selector reads `providerAdapterKeys` from the backend registry. Configure credentials through the provider credential operations and add capabilities for the methods, currencies, and limits the provider actually supports.
3. Activate the provider and create routing rules for it. Routing considers lower priority numbers first. Disable or demote the corresponding mock routes to move new traffic. Keep the old provider available for refunds on payments that still reference it. The adapter binding of an existing provider record is fixed.

### Refunds and event delivery

```mermaid
flowchart TD
    CREATE["createRefund"] --> PENDING["Persist the refund and wait for approval"]
    PENDING -->|"refund ID"| PROCESS["processRefund"]
    PROCESS --> QUEUE["Queue saga and return the current refund status"]
    QUEUE --> ADAPTER["Worker calls the provider with the refund ID"]
    ADAPTER --> RESULT{"Provider result"}
    RESULT -->|"approved"| LEDGER["Post the reverse transfer and update states"]
    RESULT -->|"failed"| FAIL["Record the failure"]
    LEDGER --> OUTBOX[("outbox_events")]
    FAIL --> OUTBOX
    OUTBOX --> PUBLISH["OutboxPublisher reads dispatchable events"]
    PUBLISH --> AUDIT["AuditOutboxHandler"]
    PUBLISH --> NOTIFY["NotificationOutboxHandler"]
    PUBLISH --> STATUS["Record delivery status or schedule a retry"]
```

Domain operations write events to the outbox in the same transaction as their state change. The publisher claims one committed event per transaction using `FOR UPDATE SKIP LOCKED`. Audit and notification handlers write in that transaction, and the publisher commits their writes together with the `PROCESSED` status. Both inserts deduplicate by event ID in PostgreSQL.

When a handler fails, a savepoint rolls back the handler writes and keeps the claim locked while the publisher records the failed attempt. The next attempt uses exponential backoff starting at five seconds. After five failed attempts, or if no handler matches the event type, the publisher marks the event as `DEAD`. Other events can continue to process while a failed event waits for its next attempt.

## Local troubleshooting

| Symptom | What to check |
| --- | --- |
| PostgreSQL rejects the `app_user` login | Check that the role exists and its database password matches `POSTGRES_APP_PASSWORD`. |
| Spring cannot resolve `PROVIDER_CREDENTIALS_KEY` or initialize `CryptoService` | Check the variable name, working directory, and decoded key length. |
| Flyway cannot apply a migration | Check PostgreSQL connectivity and the Flyway user's privileges on the schema and for role management. |
| GraphQL returns an access error | Check the session, permissions returned by `me`, and record ownership. |
| No payment provider is found | Check the method, currency, routing rule conditions, and provider status. |
