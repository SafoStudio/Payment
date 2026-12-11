# Local mock PSPs

An independent Spring Boot application for demonstrating the PSP Hub without external payment
accounts. It owns its simulated accounts, charges, refunds and callback queue. It does not read
the hub database or import backend classes. These are fictitious providers with our own HTTP
protocol; they do not emulate any real provider's API.

| Provider | Hub adapter | Methods | Currencies |
| --- | --- | --- | --- |
| Atlas Cards | `atlas-card-mock` | CARD | USD, EUR |
| River Bank | `river-bank-mock` | BANK_TRANSFER | USD, EUR |
| Orbit Wallet | `orbit-wallet-mock` | WALLET | USD, EUR |
| Summit Pay | `summit-pay-mock` | CARD, BANK_TRANSFER, WALLET | USD, EUR |

From the repository root:

```powershell
npm run mock:providers
```

The service binds to `127.0.0.1:18090`. `GET /health` and `GET /v1/providers` show availability and
capabilities. `MOCK_PSP_PORT`, `MOCK_PSP_PUBLIC_URL`, `MOCK_PSP_DATA_FILE` and `MOCK_PSP_ADMIN_KEY`
override the defaults. The default admin key is `demo-admin-local-only`; only fictitious local
credentials belong here. The ignored `.data/state.json` contains simulator state and mock signing
keys. Atomic file replacement and an exclusive process lock protect the snapshot. Keep the same
data file when restarting the service. A corrupt snapshot fails startup instead of resetting money.

In another terminal, `npm run demo:providers` provisions one fictitious simulator account per
provider, charges 100 USD, refunds 10 + 20 + 70 USD, and prints a hosted checkout link. It saves
mock credentials and references under ignored `target/mock-providers-demo/`. This script exercises
the simulators; hub accounts, grants, balances and routing are configured separately through the
hub's existing platform controls. It does not enable hub financial workers.

## Account and operation API

Provision a root account with `POST /admin/{provider}/accounts`, header `X-Mock-Admin-Key`:

```json
{
  "accountId": "3b73a785-9b81-4894-91f9-3405f9970353",
  "apiKey": "local-demo-api-key-123456",
  "webhookSecret": "local-demo-signing-secret-12345678901234567890",
  "webhookUrl": "http://127.0.0.1:8080/webhooks/mock/3b73a785-9b81-4894-91f9-3405f9970353"
}
```

Use the hub root account UUID as `accountId`. An account's provider is immutable; repeating this
admin command can rotate its mock credentials and callback URL. Callback destinations are restricted
to loopback HTTP origins, with redirects disabled. Set `webhookUrl` to null to disable callbacks.

All `/v1/{provider}/operations...` and `/deliveries...` requests require `X-Mock-Account` and
`X-Mock-Key` headers. `POST /v1/{provider}/operations` accepts:

```json
{
  "operationId": "eb3cdd5e-8bd6-4fe3-af47-f8083a997a19",
  "kind": "SALE",
  "originalReference": null,
  "amount": "100.00",
  "currency": "USD",
  "method": "CARD",
  "metadata": { "bindingId": "merchant-binding-id" },
  "scenario": "SUCCESS"
}
```

The account/operation key is permanent. Repeating the same canonical request returns its existing
operation. Changed money, source, method, metadata or scenario conflicts with that key. A REFUND
uses a new operation ID, the original SALE reference and the same currency, method and binding
metadata. Successful and pending refunds share an atomic original-charge quota; declined refunds
release their simulator quota. Concurrent refunds cannot exceed the captured charge.

`GET /v1/{provider}/operations/{operationId}` queries the existing operation. An absent key returns
UNKNOWN, because an old submit may still be in flight. It never invents authoritative NOT_EXECUTED.
`GET /v1/{provider}/operations` lists only that account's operations.

| Scenario | Behavior |
| --- | --- |
| SUCCESS | Immediate confirmed result and callback |
| DECLINE | Final decline |
| PENDING | Pending, then completion after about two seconds |
| CUSTOMER_ACTION | Opaque hosted checkout URL; approve or decline without entering card data |
| TIMEOUT_AFTER_ACCEPT | Persist success, delay the response for 12 seconds by default, then return HTTP 504; the client may time out earlier and recover by the same key |
| LOST_CALLBACK | Persist success without queuing a callback; recover by status |
| DUPLICATE_CALLBACK | Two deliveries of the same event ID and original payload |
| DUPLICATE_CALLBACK_NEW_EVENT_ID | Two separately signed events with distinct IDs for the same operation and outcome |
| OUT_OF_ORDER | Success callback precedes the earlier pending callback |
| TRANSIENT_BEFORE_ACCEPT | HTTP 503 with explicit non-acceptance; no operation is stored |
| RATE_LIMIT | HTTP 429 with Retry-After and explicit non-acceptance; no operation is stored |
| PENDING_MANUAL | Pending until an explicit completion; elapsed time never invents failure or releases refund capacity |
| STATUS_LAG | Accepted success and webhook, but the first two status queries still report pending; the lag survives restart |
| FENCED_NON_EXECUTION | Persist authoritative non-execution for that SALE key; any delayed retry with the same key cannot charge |

`POST /v1/{provider}/operations/{operationId}/complete?success=true` completes a pending operation.
Conflicting final outcomes are rejected. Checkout tokens expire after 15 minutes by default. At
the deadline, an unfinished checkout becomes `FINAL_DECLINE` with `MOCK_CHECKOUT_EXPIRED`.
The callback and status response expose that outcome, and the original operation key stays final
across restarts and retries. For a shorter local test, set `MOCK_PSP_CHECKOUT_TTL_MS` directly
or `APP_MOCK_PSP_CHECKOUT_TTL_MS` in the packaged application's `.env.app`.
Browser completion changes simulator state. The hub confirms the outcome through its status query.
`mock-psp.lost-response-delay-ms` configures the accepted-operation response delay (0–30000 ms).

## Callback protocol and hub connection

The sender persists delivery before network I/O, uses a fresh signing timestamp on every attempt,
retains the original event ID/body across retries, and acknowledges only HTTP 2xx. Failed deliveries
back off, survive restart, and stop after 12 attempts. `GET /v1/{provider}/deliveries` lists delivery
metadata. `POST /v1/{provider}/deliveries/{deliveryId}/redeliver` explicitly queues the same event again.
Callbacks cover SALE and REFUND. Payout status and settlement evidence come from the operation and
report APIs. Pending payout callbacks from older snapshots are marked dead on startup.

Headers are `X-Mock-Provider`, `X-Mock-Account`, `X-Mock-Timestamp` (Unix seconds) and
`X-Mock-Signature` (`v1=` followed by lowercase hex HMAC-SHA256). The signed bytes are
`timestamp + "." + provider + "." + accountId + "." + originalBody`. The hub rejects ambiguous duplicate
headers, checks the timestamp within five minutes, verifies the original bytes, and deduplicates
by trusted root account/event ID.

In the hub, create a SANDBOX root account for the corresponding catalog entry, configure account
and merchant method/currency capabilities, and write the matching `api_key` and `webhook_secret`
through the existing encrypted secret controls. An optional `mock_scenario` credential selects a
scenario for new operations; the default is SUCCESS. The hub's HTTP adapter origin defaults to
`http://127.0.0.1:18090` and can be set with `payment.mock-providers.base-url`.

To enable the hub's callback endpoint, configure a server-owned binding and a current PLATFORM
SERVICE grant containing `platform:provider_event:ingest` and `platform:provider_event:process`:

```yaml
payment:
  mock-webhooks:
    enabled: true
    bindings:
      - account-id: 3b73a785-9b81-4894-91f9-3405f9970353
        provider: atlas-card
        platform-entity-id: YOUR_PLATFORM_UUID
        service-id: YOUR_SERVICE_UUID
        grant-id: YOUR_GRANT_UUID
        grant-version: 0
```

This endpoint is disabled by default. Body/header account IDs cannot create bindings or select a
grant. The intake service decrypts only that exact mock account's signing key; API credentials remain
unavailable to it. Signing key revocation/version is checked again inside the receipt commit.
Callbacks route to the original fenced SALE/REFUND status query. They do not directly post ledger
entries or confirm money from browser returns. Automatic hub financial workers remain controlled
separately. If routing is temporarily busy, the hub returns 503 after committing the receipt so the
simulator retries the original event; repeated delivery reuses that receipt. The original in-process
`mock` adapter remains for existing regression fixtures.

The simulator exposes hosted URLs in operation responses and its operation listing. The hub persists
an accepted hosted instruction atomically with the fenced provider result and exposes it as
`customerActionUrl` in the tenant-scoped internal payment status while customer action is required.
The merchant status endpoint returns this URL while customer action is required. Final outcomes
clear it. See the [Merchant API](../backend/MERCHANT_API.md) for the status contract.

## Tests

```powershell
npm run test:providers
npm run test:tenancy
npm run check
```

`test:providers` uses temporary local files and loopback HTTP; it does not need PostgreSQL.
`test:tenancy` also runs the hub authorization, inbox, webhook signing and fenced financial tests
against `payment_test`. It first packages the simulator, then launches a separate JVM from the
executable JAR to test all four providers, signed HTTP callbacks, real network timeouts, hosted
checkout, partial refunds, status lag, duplicate/out-of-order delivery and forced restart through
the real hub adapters and ledger. A separate HTTP test exercises the opt-in servlet/security chain.
Tests and migrations are separate from running the simulator.

The simulator deliberately uses its own file store rather than the hub's database. For a single local
simulator process, atomic snapshots and an exclusive writer lock cover the required durability and
concurrency. A separate PostgreSQL instance would add setup without improving these demo scenarios.
