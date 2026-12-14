# Merchant API and webhooks

The `/api/v1` contract currently operates in SANDBOX. The [OpenAPI specification](merchant-api.openapi.yaml) describes the request and response shapes. GraphQL remains the cookie-session interface for workspace management.

## API keys

Open an organization's **API keys** page as OWNER, ADMIN or SANDBOX DEVELOPER. Issue a key with an explicit expiry, copy its secret once, and keep it on the merchant server. The database stores its SHA-256 hash. Listing and audit do not return the secret. Rotation immediately revokes the previous key and preserves its scopes; revocation also invalidates previously resolved contexts at the next database read/command boundary.

Keys belong to the organization, independently of the issuer's subsequent session or membership. Organization suspension disables them. The issuer remains immutable audit evidence and cannot independently approve a refund requested through their key.

| Scope | Use |
| --- | --- |
| `org:payment:read` | Read an own payment; required on every key |
| `org:payment:create` | Create payments |
| `org:refund:read` | List an own payment's refunds |
| `org:refund:request` | Request refunds and cancel unreserved API requests; requires refund and payment read |

Send `Authorization: Bearer <secret>`. Cookie and Basic authentication do not authenticate this API. Organization/environment headers are rejected: the key fixes both. Keys provide no identity, platform, approval, provider-secret or integration-management permissions. Each key permits 120 authenticated requests per fixed UTC minute. Rate-limited responses return `429` and `Retry-After: 60`. Responses use `Cache-Control: no-store` and a server-generated `X-Request-Id`; error bodies contain `code` and `requestId` without SQL or provider details.

## Payment and refund commands

```http
POST /api/v1/payments
Authorization: Bearer <key>
Content-Type: application/json
Idempotency-Key: order-2026-001

{"amount":"10.00","currency":"USD","method":"CARD","merchantReference":"order-2026-001"}
```

The response is `202 {"id":"<payment UUID>","status":"ACCEPTED"}` with a `Location` pointing to `GET /api/v1/payments/<id>`. Optional `bindingId` selects an own eligible binding. Without it, enabled own routing rules are evaluated by priority then ID. A server-owned policy chooses the execution grant, a 24-hour business deadline and a 5-second provider timeout. Requests cannot choose workers, grants or approval identities.

`Idempotency-Key` is mandatory on both creation POST routes and contains 1–200 ASCII letters, digits or `._:-`. A repeated logical command returns the same ID, including after routing changes, timeout, process restart or a lost response. Changed business fields with the same key return `409`. A matching merchant reference aliases the existing payment instead of charging again; changing its amount, currency, method or binding conflicts. Preserve the exact same logical request and key when retrying.

```http
POST /api/v1/payments/<payment UUID>/refunds
Authorization: Bearer <key with refund scope>
Content-Type: application/json
Idempotency-Key: refund-order-2026-001-1

{"amount":"3.00","currency":"USD","reason":"Customer request"}
```

This returns `202 {"id":"<refund UUID>","paymentId":"<payment UUID>","status":"ACCEPTED"}` and a `Location` for its refund list. A new refund has state `REQUESTED`. The command holds refundable quota, preserves the original account/capture/reference and records an API_KEY maker. It does **not** approve or dispatch the refund. The existing internal accounting workflow must prepare its immutable proposal, obtain independent platform FINANCE approval, reserve funds and explicitly schedule execution. Revoking the maker key blocks a new refund submission; querying/accounting for already dispatched obligations follows the existing recovery rules. Concurrent requests cannot exceed the original captured quota.

`GET /api/v1/payments/<id>` returns scoped payment status, accounting/review/funding flags and a `customerActionUrl` only while customer action is needed. `GET /api/v1/payments/<id>/refunds` returns an array of refund states and exact decimal amounts, newest first. The page size defaults to 50 and accepts `limit` from 1 to 50. When the response includes `X-Next-Cursor`, pass it as `after` on the next request for the same payment. Foreign or missing payments return the same `404`. There are no public endpoints for approvals, ledger edits, arbitrary repair or dispatch.

`POST /api/v1/payments/<payment UUID>/refunds/<refund UUID>/cancel` with an empty body cancels an unreserved API-created request and releases its workflow quota exactly once. It returns `200` with `id`, `paymentId`, `status: CANCELLED`, including an identical retry; no idempotency header is needed. A current key with refund-request scope may cancel another API key's request in the same organization, so revocation/expiry cannot orphan quota. It cannot cancel a human-made request, affect another payment/organization, or release an existing ledger reservation (`409`). Original maker evidence remains unchanged and the cancellation actor is audited separately. Human makers retain their existing cancellation authority for their own human requests.

Amounts are decimal **strings** with the currency's supported precision, currently USD/EUR. Floating-point JSON numbers, extra authority fields, duplicate JSON fields and trailing documents are rejected. POST bodies are limited to 8 KiB, including chunked requests. A `202` acknowledges the command; use status reads and events to observe its outcome. Missing provisioning returns `503` without accepting a new command.

## Webhook endpoints and signatures

Use the organization's **Webhooks** page to create endpoints, select subscriptions, rotate signing secrets, enable/disable delivery, inspect attempts and replay a completed/dead delivery. The URL and subscriptions are immutable; replace an endpoint to change them. Up to 100 endpoints may be registered per organization. Keys are encrypted with AES-GCM and organization/environment/endpoint/version AAD; only the new secret is shown once. During rotation the receiver should accept the previous and current secrets for at least 10 minutes for in-flight requests and clock skew. Retries use the current signing version.

Encryption uses the versioned provider credential master-key ring. Keep a referenced master version in `PROVIDER_PREVIOUS_KEYS` when changing `PROVIDER_CREDENTIALS_KEY` / `PROVIDER_ACTIVE_KEY_VERSION`, until current endpoint secrets have been rotated to the new master.

Subscriptions are `payment.created`, `payment.updated`, `payment.captured`, `payment.funded`, `refund.requested`, `refund.approved`, `refund.updated`, `refund.cancelled`. They apply to new events while the endpoint is enabled; enabling an endpoint does not backfill events created while it was disabled. Disabling pauses its existing pending deliveries. A request already in flight may finish.

Each payload is an immutable version-1 envelope:

```json
{
  "id": "<immutable event UUID>",
  "type": "payment.created",
  "schemaVersion": 1,
  "organizationId": "<organization UUID>",
  "environment": "SANDBOX",
  "createdAt": "2026-12-04T12:00:00.000000Z",
  "aggregateVersion": "0",
  "data": {
    "paymentId": "<payment UUID>",
    "status": "CREATED",
    "amount": "10.0000",
    "currency": "USD",
    "merchantReference": "order-2026-001"
  }
}
```

Refund events include `refundId`; optional fields depend on the event. The envelope omits root accounts, provider references, credentials and internal approval details. Events can arrive after a later state or out of order; re-read the API for current state.

Headers identify `Webhook-Id`, `Webhook-Delivery-Id`, `Webhook-Endpoint-Id`, `Webhook-Key-Id` (integer signing version), `Webhook-Timestamp` (Unix seconds) and `Webhook-Signature` (`v1=<lowercase hex>`).

Verify HMAC-SHA256 with the signing secret's **UTF-8 text bytes**, over ASCII `timestamp + "."` followed by the **original request body bytes**. Do not Base64-decode the secret or reserialize JSON. Use a constant-time comparison, reject timestamps more than 300 seconds in the past or future, and check the signed envelope's organization/environment and ID against your configuration and `Webhook-Id`. Select the secret using endpoint ID and signing version. TLS is still required.

Delivery is at least once. Persist the event and deduplicate its immutable ID transactionally before returning `2xx`. A worker can crash after your commit but before its acknowledgement. Replay preserves both event and delivery IDs and exact body, while signing each request with the current timestamp/key. Never repeat a charge/refund merely because a notification was delivered again.

The hub persists a separate delivery and fenced lease for each endpoint. It sends outside database locks, records attempt outcome/key/grant provenance, retries network errors, `408`/`425`/`429`/`5xx` with bounded exponential backoff and jitter, and honours numeric `Retry-After` up to one hour. There are at most 8 attempts per cycle and 5 operator-authorized replay cycles. Other `4xx`, redirects, blocked destinations and invalid signing configuration terminate the cycle. One recipient's acknowledgement never consumes another's event. Histories use organization-bound pagination; replay is available only to authorized session users.

## Worker provisioning

Workers are disabled by default. The migration owner must explicitly provision:

1. A current PLATFORM/SANDBOX service grant for the entity, with `platform:payment:execute`, `platform:refund:execute`, `platform:task:execute`, `platform:ledger:post`, `platform:provider_secret:execute`; a matching `worker_assignments(login_role='app_worker', service_id)` row; and `merchant_execution_policies(organization_id, environment='SANDBOX', platform_entity_id, service_grant_id)` for each authorized organization/entity. Existing verified bindings, capabilities, fees/books and provider configuration are also required.
2. A separate ORGANIZATION/SANDBOX service grant with `org:webhook:deliver`, the same organization's scope ID and an expiry; its `app_worker` assignment; and `merchant_webhook_workers(organization_id, environment='SANDBOX', service_grant_id)`.
3. The database login/password for the restricted `app_worker` role. It must never be the migration-owner credential. Local queue tests use the provisioned `POSTGRES_APP_PASSWORD`; production deployments should use separate queue credentials.

Set `MERCHANT_WORKER_PASSWORD`, `MERCHANT_EXECUTION_SERVICE_ID` and `MERCHANT_WEBHOOK_SERVICE_ID` to those explicitly provisioned identities, then enable the desired worker with `MERCHANT_EXECUTION_ENABLED=true` and/or `MERCHANT_WEBHOOKS_ENABLED=true`. The execution worker uses current SERVICE authority and claims only SANDBOX PAYMENT_EXECUTE/REFUND_EXECUTE tasks, even if a service identity is shared with LIVE or other task types; it does not impersonate a user or auto-approve refunds. No migration seeds these grants or assignments, and no HTTP request can create them. Disable a worker or revoke its scoped grant to stop new claims.

The webhook sender accepts public HTTPS destinations on port 443, checks every DNS answer at registration and every attempt, and connects to a validated IP with TLS hostname/SNI verification. Private/link-local/metadata/multicast/special ranges, user info, query credentials, fragments, proxies and redirects are blocked. DNS concurrency, headers and network time are bounded. Production egress policy should also deny private/metadata ranges at the network layer. For the local SANDBOX demo only, set an exact origin such as `MERCHANT_WEBHOOK_SANDBOX_LOOPBACK_ORIGINS=http://127.0.0.1:18092`; this exception cannot be used in LIVE or for another host/port.

The connection policy follows [OWASP's SSRF guidance on checked addresses and redirects](https://cheatsheetseries.owasp.org/cheatsheets/Server_Side_Request_Forgery_Prevention_Cheat_Sheet.html). Special-address exclusions were reviewed against the [IANA IPv4](https://www.iana.org/assignments/iana-ipv4-special-registry) and [IANA IPv6](https://www.iana.org/assignments/iana-ipv6-special-registry) registries.

## Local merchant demo

Create an enabled `http://127.0.0.1:18092/events` endpoint subscribed to `payment.created`, enable the exact SANDBOX origin above, and configure both scoped workers. Use a CARD/USD-capable mock binding, such as Atlas Cards or Summit Pay. Save the once-shown API key (payment read/create) and webhook secret as local environment variables:

```text
MERCHANT_API_KEY=<once-shown sandbox key>
MERCHANT_WEBHOOK_SECRET=<once-shown signing secret>
MERCHANT_ORGANIZATION_ID=<organization UUID>
MERCHANT_PAYMENT_BINDING_ID=<own verified mock binding UUID>
```

Run `npm run demo:merchant`. It starts a loopback receiver, creates a payment twice with the same idempotency key, checks the returned IDs and conflict behavior, polls status and verifies/durably deduplicates the signed event. It stores safe event/payment IDs and the client command reference in ignored `target/merchant-demo`; secrets are not logged. Restarting resumes the same persisted command, including after a lost response. To intentionally create a new payment, choose a new `MERCHANT_DEMO_REFERENCE`; changing the binding on an existing stored command is rejected. `npm run demo:merchant -- --listen` keeps the receiver running for manual replay from the workspace; `--pay` submits/polls using an already running receiver. A key for another organization sees `404`; a revoked key sees `401`.

The demo receiver uses signing version `1` by default. After rotation set `MERCHANT_WEBHOOK_KEY_ID` to the current endpoint signing version. For a transition period it can also accept `MERCHANT_WEBHOOK_PREVIOUS_KEY_ID` with `MERCHANT_WEBHOOK_PREVIOUS_SECRET`.
