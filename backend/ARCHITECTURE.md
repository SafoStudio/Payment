# PSP Hub architecture

PSP Hub manages merchant-facing payments in organization workspaces while the platform owns PSP accounts, credentials and settlement books. The backend is a modular Spring Boot application. PostgreSQL provides the transaction boundary for authorization, state transitions, reservations, ledger posting and durable work. The mock PSP process has its own HTTP API and persistent store. The supported financial flows described here use SANDBOX.

## Components and entry points

```mermaid
flowchart LR
    Browser["Angular workspace"] -->|"Session and CSRF"| Web["GraphQL and browser HTTP"]
    Store["Merchant server"] -->|"Scoped bearer key"| API["Merchant REST API"]
    PSP["Mock PSP or bank adapter endpoint"] -->|"Signed callback"| Inbox["Provider inbox"]
    Web --> Services["Domain services and scoped SQL"]
    API --> Services
    Inbox --> Services
    Services --> PG[("PostgreSQL")]
    Queue["Worker dispatch"] -->|"Claims as app_worker"| PG
    Queue -->|"Scoped business writes as app_user"| Services
    Queue -->|"SALE, REFUND, QUERY, payout and reports"| PSP
    Queue -->|"Signed delivery and retries"| Receiver["Merchant webhook receiver"]
    Web --> Diagnostics["SANDBOX diagnostics"]
    Diagnostics -->|"Normalized statuses"| Model["Private Ollama process"]
    Diagnostics -->|"Run and recommendation audit"| PG
```

| Module | Responsibility |
| --- | --- |
| `user`, `organization` | Identity, browser sessions, passkeys, memberships, invitations and request context. |
| `provider`, `routing` | Catalog, root accounts, credential versions, merchant bindings, routing decisions, circuit signals and mock adapters. |
| `merchant` | Merchant REST commands, key authentication, outgoing webhook endpoints, queues and delivery. |
| `payment`, `refund`, `worker` | Durable operations, provider attempts, worker claims, outcome observation and recovery. |
| `ledger`, `fee` | Book ownership, balanced journals and entries, reservations, caps, pricing and audit projections. |
| `treasury` | Settlement import and funding, reconciliation cases, holds, verified payout destinations and payout execution. |
| `operations`, `notification`, `diagnostics` | Operator timelines, scoped support access, sales holds, metrics, tenant notifications and optional diagnosis. |
| `shared` | Money and cursor types, request and execution contexts, transaction/RLS integration and shared security contracts. |

HTTP controllers map requests to use cases. Repositories use Spring Data JDBC or scoped JDBC routines and projections. Domain modules own their repositories. Migration scripts define the constraints, indexes, RLS policies and commands that enforce cross-record invariants.

## Scope and data ownership

Browser authentication uses a versioned server session. Password and passkey login rotate the session identifier. Write requests carry a CSRF token. For tenant GraphQL, the selected organization and environment go through membership resolution. Platform roles are checked separately. A merchant bearer token resolves to an organization and an explicit permission set. Provider callbacks use their own signature and account mapping.

`ExecutionTransactions` binds the resolved `ExecutionContext` to a transaction. `RlsConnection` installs scoped PostgreSQL settings. RLS and command routines check the active user or service grant, environment and relevant scope. Composite foreign keys constrain payment and refund references to the matching tenant, currency and provider binding. Platform Finance, Support, Risk and Admin have distinct permissions. Support access to a tenant payment requires a time-limited owner-issued grant and records an audit event.

```mermaid
erDiagram
    USERS ||--o{ ORGANIZATION_MEMBERSHIPS : joins
    ORGANIZATIONS ||--o{ ORGANIZATION_MEMBERSHIPS : contains
    ORGANIZATIONS ||--o{ ORGANIZATION_INVITATIONS : issues
    PLATFORM_ENTITIES ||--o{ PROVIDER_ACCOUNTS : operates
    PROVIDERS ||--o{ PROVIDER_ACCOUNTS : implements
    PROVIDER_ACCOUNTS ||--o{ MERCHANT_PROVIDER_ACCOUNTS : backs
    ORGANIZATIONS ||--o{ MERCHANT_PROVIDER_ACCOUNTS : connects
    MERCHANT_PROVIDER_ACCOUNTS ||--o{ PAYMENTS : routes
    PAYMENTS ||--o| PAYMENT_OPERATIONS : executes
    PAYMENT_OPERATIONS ||--o{ PROVIDER_ATTEMPTS : records
    PROVIDER_ATTEMPTS ||--o{ PROVIDER_ATTEMPT_OBSERVATIONS : receives
    PAYMENTS ||--o{ REFUND_REQUESTS : references
    PLATFORM_ENTITIES ||--o{ BOOKS : owns
    BOOKS ||--o{ LEDGER_ACCOUNTS : groups
    BOOKS ||--o{ LEDGER_JOURNALS : records
    LEDGER_JOURNALS ||--|{ LEDGER_ENTRIES : balances
    LEDGER_ACCOUNTS ||--o{ LEDGER_ENTRIES : receives
    SETTLEMENT_REPORTS ||--o{ RECONCILIATION_CASES : identifies
```

The diagram shows selected relationships. The [migrations](src/main/resources/db/migration/) define the full keys and cardinalities. Books are scoped by platform entity, environment and currency. Platform asset accounts model pooled PSP funds. Organization-attributed accounts model merchant liabilities, reserves and receivables. Merchant projections expose the organization’s balances and activity. Journals and entries are immutable, use exact currency amounts, and balance inside a book.

## Payment routing, execution and recovery

```mermaid
sequenceDiagram
    participant M as Merchant or workspace
    participant A as Command service
    participant D as PostgreSQL
    participant W as Execution worker
    participant P as PSP
    M->>A: Create SALE with idempotency key
    A->>D: Check scope, validate binding, persist route and receipt
    D-->>A: Durable receipt and payment ID
    A-->>M: Accepted command and payment ID
    W->>D: Claim task, persist attempt and provider operation ID
    W->>P: SUBMIT using stable provider operation ID
    alt Provider confirms success
        P-->>W: Authoritative observation
    else Result is uncertain
        W->>D: Persist UNKNOWN and schedule status recovery
        W->>P: QUERY the existing operation
        P-->>W: Provider status for the same operation
    end
    W->>D: Record result with lease token and fence
    opt Confirmed success
        W->>D: Post capture and fee in the ledger
        W->>D: Acknowledge work and expose updated state
    end
    M->>A: Read payment status using payment ID
```

The stored request fingerprint detects idempotency-key reuse with different input. A route snapshot preserves the original routing decision. Matching uses tenant, environment, method, currency, amount and account eligibility. Equal-priority rules have deterministic ordering. Provider and organization execution budgets, backoff and circuit state bound pressure from retries.

The queue persists a lease token, a monotonically increasing fence and a retry schedule. The worker persists dispatch state before a network call and records the result in a new transaction. Stale workers cannot post against an obsolete fence. Accounting can resume after a confirmed external outcome. A second SALE route is allowed only after an authoritative query confirms the first route did not execute and the failover policy permits it. An unknown result stays attached to the original provider operation.

## Refunds, settlement and payouts

```mermaid
flowchart TD
    Sale["Captured SALE"] --> Refund["Partial refund request"]
    Refund --> Approval["Independent approval and reserve"]
    Approval --> PSPRefund["Refund against original PSP operation"]
    PSPRefund --> RefundResult["Confirm outcome and post or release reserve"]
    Report["Authenticated PSP report"] --> Import["Persist and reconcile report lines"]
    Import --> Case["Open cases for mismatches"]
    Import --> Funding["Approved funding against eligible lines"]
    Funding --> Available["Merchant available funds"]
    Available --> Payout["Payout with verified destination"]
    Payout --> PayoutReserve["Independent approval and liquidity reservation"]
    PayoutReserve --> Bank["Submit or recover bank operation"]
    Bank --> PayoutResult["Post disbursement or release reserve"]
    Case --> Review["Review evidence and request supported repair"]
```

Refund capacity is checked against the captured amount and existing requests. A refund also requires eligible merchant funds and the applicable platform approval. Provider references, binding and currency come from the original capture. Settlement import retains report provenance and line fingerprints. Reconciliation compares local outcomes and postings with report evidence and tracks exceptions. Payouts reserve liquidity and bind approvals to a verified destination snapshot before dispatch. An approved payout can resume status recovery after a lost response. Posting and reservation release are guarded independently of provider calls.

## Callbacks and outgoing delivery

A signed provider callback is accepted into a durable deduplicated inbox. Routing maps it to the exact provider account, operation kind and identifiers. The inbox can prompt a status query. Authoritative provider observations drive the financial transition and ledger posting.

Outgoing webhooks use committed event data and recipient-specific deliveries. Delivery attempts, retry timing, endpoint key versions and replay are tracked separately. The worker signs each payload and checks destination policy before transport. Notification projections apply recipient and organization scope. The merchant endpoint contract, signature format and replay handling are in [Merchant API](MERCHANT_API.md).

## Diagnostics and deployment

Platform Finance can request a recommendation for a payment or reconciliation case within the configured SANDBOX platform entity. The API sends normalized statuses and outcomes to local Ollama. It limits the model’s action choices, waits under a deadline and rechecks scope and evidence before returning a proposal. The audit records actor, subject, evidence, policy version and outcome. The operator uses the existing review and approval flows for any follow-up.

```mermaid
sequenceDiagram
    participant F as Platform Finance
    participant A as Diagnostics
    participant D as PostgreSQL
    participant O as Ollama
    F->>A: Request SANDBOX diagnosis
    A->>D: Recheck read authority and record evidence
    A->>O: Send normalized facts and permitted action codes
    O-->>A: Return a proposed action code
    A->>D: Verify current scope and evidence, finalize audit
    A-->>F: Return proposal or diagnostic outcome
```

The [independent Docker app](../docker-compose.app.yml) has its own PostgreSQL, pgAdmin, simulator, mail and model volumes. Its browser proxy serves the static Angular build and forwards same-origin API traffic. The [development Compose stack](../docker-compose.yml) supports local tooling and `payment_test`. The [staging configuration](../ops/README.md) uses separate secrets, migration credentials, HTTPS, private metrics and recovery procedures.
