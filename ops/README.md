# Payment staging and recovery

Staging runs the `prod` profile against a separate PostgreSQL database and synthetic SANDBOX tenants. Keep real PSP, customer and treasury credentials outside this environment. Supply `STAGING_RP_ID`, `STAGING_ORIGIN`, `STAGING_TLS_DIRECTORY` and `STAGING_SECRETS_DIRECTORY` through the deployment configuration. The RP ID is the exact browser host without a port. The origin includes `https://` and the port when non-default. Install a certificate trusted by staging browsers. The default binding is `127.0.0.1:8443`.

## Release

1. Record the Git SHA, images by digest, current Flyway versions and the previous API/web release. Run **Release checks** from GitHub Actions after approval to run the checks. It builds the backend, generates GraphQL client types, runs tests, migrates disposable PostgreSQL as `payment_migrator`, restores its schema into a separate database, and checks HTTPS readiness after API restart and private metrics. Review the populated staging restore and failure drills before promotion.
2. Put `postgres_password`, `migrator_password`, `app_password`, `app_worker_password`, `provider_credentials_key` and `provider_previous_keys` in the external secret directory. Use an empty `provider_previous_keys` file when no previous keys are needed. The simulator also needs `mock_psp_admin_key`. Restrict files to the deployment administrator and the consuming container user or use a secret manager that mounts them with per-service access. For Compose file secrets, check permissions on the source files since they are bind mounts. The Java container runs as UID/GID `10001`. Keep `tls.key` inside the separate TLS mount.
3. Run the staging commands from the repository root with the intended release configuration and a dedicated staging host. Archive the migration `info` outputs and readiness results with the release SHA.

```sh
docker compose -f ops/staging-compose.yml run --rm migrate info
docker compose -f ops/staging-compose.yml run --rm migrate migrate
docker compose -f ops/staging-compose.yml run --rm migrate validate
docker compose -f ops/staging-compose.yml --profile monitoring up -d --build
curl --fail --cacert "$STAGING_TLS_DIRECTORY/tls.crt" "$STAGING_ORIGIN/readyz"
```

`/livez` checks the running process. `/readyz` includes database connectivity. Scrape `/actuator/prometheus` on loopback port `8081` in the API network namespace. The private Prometheus instance evaluates the rules in `prometheus/alerts.yml`. Configure its deployment-specific Alertmanager receiver and verify a test notification reaches the on-call contact before using it for the pilot. Review alert thresholds against the observed queue and PSP baseline. Use `X-Request-Id` to join HTTP logs to the persisted `correlationId` in audit and execution records. Metrics use aggregate counts, with no payment, tenant, or account IDs as labels.

The migration role owns the schema and has `BYPASSRLS` for existing `SECURITY DEFINER` commands. The API runs as `app_user` and workers run as `app_worker`, both with `NOBYPASSRLS`, `NOINHERIT` and no role memberships. The API container has no migrations or database administrator credentials. Worker switches start disabled. Enable one at a time once the exact SANDBOX service grant, version, queue assignment and the corresponding test fixture are configured. The optional `simulator` profile persists its state in `simulator-data` and listens on loopback only. Recreate the simulator and metrics sidecars together with the API when replacing its container because they share its network namespace.

## Response and recovery

| Symptom | Operator action |
| --- | --- |
| Queue lag or PSP saturation | Check active/expired grants, healthy worker replicas and PSP circuit state first. Keep SUBMIT and QUERY distinct. Compare backlog, age and lease counts before tuning capacity. |
| SALE outcomes unknown | Platform Finance can locate the payment under **Payment operations** using its ID. Platform Support needs an owner-issued grant for that payment. Query the original attempt using its original provider operation ID. Use the reconciliation case for review and authorized repair. |
| Accounting exception or reconciliation gap | Review the evidence and latest case version in **Treasury**. Use permitted repair only for supported case types. The application requires independent approval where money can move. |
| Merchant webhook dead letter | Use the tenant's **Webhooks** delivery history and inspect attempts, status and error code. Fix the destination first, then use Replay with tenant webhook write permission. Replay retains the same event and delivery identity and is bounded by the existing replay limit. |
| Stop new sales | Platform account management can pause the organization in **Payment operations** after recent sign-in. For one account, switch off `salesEnabled` in **Provider accounts**, leaving status and refund capabilities as configured. Existing QUERY operations and refunds remain subject to their usual authorization and provider configuration. An attempt whose SUBMIT was prepared before the hold can still reach the PSP. Use its original operation ID to check its outcome. Releasing the hold permits new sales. It does not restart cancelled, unsent payments. |

The organization owner issues a time-limited support grant under **Payment support** and can revoke it there. A successful read with that grant appears in both the platform and tenant audit. Check that the operator role, grant, tenant, payment, environment and expiry match. Do not paste tokens, provider payloads or secrets into the case. The `SYSTEM_RULE` and `AI` audit sources require a server-created, scoped service context and a run ID. Live automation is a separate release decision and uses the same financial approval checks.

## Centralized support logs

The API assigns `X-Request-Id` to an HTTP request. Worker and diagnostics events record their scoped `correlationId`. The proxy records the matching request ID, route category, status and duration. Its access record omits URLs, query strings, network addresses, request bodies and credentials. The packaged and staging API, web and simulator services retain rotating container logs by default. Use `docker compose logs --since 30m api web simulator` with the selected Compose files.

For the packaged SANDBOX app, set `APP_GRAFANA_PASSWORD` in `.env.app` and add the optional logging overlay from the repository root.

```powershell
docker compose --env-file .env.app -f docker-compose.app.yml -f ops/logging-compose.yml up -d --build
```

Open `http://localhost:3001` and select **Explore → Payment logs**. Default container names include the project name. Use the container label picker for renamed projects.

```logql
{project="payment-app",container=~".*-(api|web|simulator)-[0-9]+"} | json
{project="payment-app"} | json | requestId="<X-Request-Id>" or correlationId="<X-Request-Id>"
{project="payment-app"} | json | diagnosticRunId="<run UUID>"
```

Docker forwards application stdout/stderr to Fluent Bit. The collector excludes the proxy error stream from the central index and keeps the sanitized access stream. Loki retains ingested logs for seven days. Forwarding and buffering are bounded, and the optional collector can be restarted independently. On Docker Desktop, check that the daemon can reach the loopback-published forward port during acceptance. Grafana and the forward receiver bind to loopback. PostgreSQL audit and the ledger remain the durable business records.

## SANDBOX diagnosis

Platform Finance can request a diagnosis from the payment timeline in **Payment operations** or a selected case in **Treasury**. The API sends a bounded set of status codes and recent observations to local Qwen2.5 1.5B. The card shows the finding, supporting facts and a suggested step. When the model returns an invalid action or is unavailable, a rule-based recommendation uses the same verified facts. Compare the displayed recommendation source across the scenarios below. Operators use the existing controls for any follow-up.

| SANDBOX case | Expected finding and suggested step |
| --- | --- |
| `TIMEOUT_AFTER_ACCEPT` while the result is still unknown | Unconfirmed provider timeout. Inspect the existing attempt. |
| Hosted checkout expired and final decline was observed | Confirmed checkout expiry. Review the recorded evidence. |
| Provider success while capture posting is pending or in exception | Missing capture journal. Review accounting evidence. |
| Open reconciliation case for missing funding, posting, or fee mismatch | Reconciliation gap. Compare accounting and settlement evidence. |

For a model-versus-rules comparison, keep the same SANDBOX record stable for two requests. Record the finding, action, source and run ID with Ollama running. Stop Ollama and repeat against the same record to capture the rule-based result. Compare both actions against the expected step and check latency under `payment.diagnostics.duration`. The unit tests exercise the rule baseline using synthetic payment states.

Set `DIAGNOSTICS_SANDBOX_ENTITY` to the configured `PLATFORM_ENTITY_ID` of the staging platform entity with synthetic data. Leave it empty to disable access. Provision the model volume before starting the optional profile. The download container uses the ordinary Docker network. The runtime model uses an internal network shared only with the API and has no published port.

```sh
docker run -d --rm --name payment-model-download \
  -v payment-staging-diagnostic-model:/root/.ollama "${OLLAMA_IMAGE:-ollama/ollama:latest}"
docker exec payment-model-download ollama pull qwen2.5:1.5b
docker stop payment-model-download
docker compose -f ops/staging-compose.yml -f ops/diagnostics-compose.yml \
  --profile diagnostics up -d diagnostic-model api web
```

Use the same `OLLAMA_IMAGE` for provisioning and runtime. Record the image and model digests with the staging evidence. The API allows one inference at a time per instance with a 20-second deadline. The audit table `sandbox_diagnostic_runs` records the requesting actor, correlation ID, evidence snapshot, model tag, policy version, outcome, finding and validated proposal or fallback. A start without a finish indicates an interrupted or no longer authorized request. The timer `payment.diagnostics.duration` records latency and count by outcome. Use the diagnostic run ID to find the corresponding application log. Access the audit through the authorized staging database observer.

## Measure PostgreSQL before changing indexes

Use a staging clone of approved representative volume and current statistics. Prepare the tenant session context with the same active identity, membership and permissions as the application and `SET ROLE app_user` before loading `explain.sql`. Run it through `psql` with `-v tenant=… -v cursor_at=… -v cursor_id=… -v service=… -v account=… -v entity=… -v report=…`. For the first page, pass `-v cursor_at='' -v cursor_id=''`. `RESET ROLE` returns to the separately authorized staging observer for the internal worker and settlement relations. The worker statement represents the scan and join shape without lease mutations, advisory locks or capacity functions. Also capture nested plans of the running staging workload with the approved DB observer when locking or repeated capacity checks dominate the timings.

Capture plans for sparse and large tenants, first and deep pages, idle and backlogged workers, small and large settlement reports, and scrape latency for the operations snapshot. Record estimates versus actual rows, buffers, elapsed time, index usage and stats reset time. If a representative query exceeds its budget, test the proposed change on the clone against the same workload and measure write cost, disk size and contention as well. Existing payment page, queue, lease and settlement indexes provide the baseline. The SQL in this release adds no indexes for optimization.

## Crypto key rotation

Keep `PROVIDER_CREDENTIALS_KEY` as the current 32-byte base64 key and `PROVIDER_ACTIVE_KEY_VERSION` as its version. Store previous keys in the secret manager as `version:base64` entries separated by commas. Do not reuse versions. Stage the new key on every API/worker instance before enabling writes with it. Keep the old version available on every instance while requests, deliveries, replicas or supported rollback images can still need it. Roll back the application with the matching keyring and validate both key versions first.

After recent authentication, use `providerSecretMetadata` and `reencryptProviderSecrets` as a permitted platform credential operator for each exact provider account. Check counts by version and verify an authorized PSP sandbox operation. Rotate webhook signing keys through tenant webhook management with an overlap agreed with the receiver. Existing webhook key rows are immutable, so keep master key versions needed by the current keys, historic references and retained backups. Inspect only version counts in `provider_credentials` and `merchant_webhook_keys`, and check backups before removing an old key from the runtime keyring. Never log key values or put them in command-line arguments.

## Backup, restore and rollback

Agree on RPO/RTO, retention and destination with the system owner before running the pilot. Use encrypted backup storage with restricted access, checksums and recovery credentials held separately from the archive. To test a consistent failure scenario, stop staging writers and the simulator before taking the coordinated backup. Record the release, Postgres major version, time, Flyway history, simulator state and required key versions. A database dump contains credentials in encrypted form and customer data even when its contents are not printed. Keep any intermediate file on an encrypted restricted volume.

```sh
# Run under the staging backup identity. Use a protected PGPASSFILE or secret injection.
pg_dump --format=custom --file="$BACKUP_FILE" "$STAGING_DATABASE_URL"
sha256sum "$BACKUP_FILE" > "$BACKUP_FILE.sha256"
pg_restore --list "$BACKUP_FILE"
```

Restore into a newly provisioned, isolated staging database with the same roles and compatible PostgreSQL version. Use an authenticated restore administrator so existing ownership and ACLs can be replayed. Change connection targets through protected configuration. Keep all workers disabled and external delivery blocked while checking the data. Restore simulator state separately on the isolated stack before enabling reconciliation.

```sh
sha256sum --check "$BACKUP_FILE.sha256"
pg_restore --exit-on-error --single-transaction --dbname="$EMPTY_RESTORE_DATABASE_URL" "$BACKUP_FILE"
```

Compare Flyway checksums, row counts, book totals by currency, idempotency receipts, and pending/leased task counts to the backup evidence. Verify cross-tenant reads are denied using the real runtime role. Verify access to credentials by operation outcome and key version only. For recovery after a restart, interrupt a synthetic SALE after remote acceptance and before local acknowledgement, then start a fresh API/worker and simulator on their persistent volumes. Verify QUERY finds the original result, the provider operation ID stays stable, and only one capture journal exists. Repeat with an expired delivery lease and verify replay keeps the delivery ID. Record actual elapsed recovery time and the person who verified the results.

For application rollback, disable affected worker switches, retain the migrated schema and redeploy the approved previous API/web image pair. Verify that pair against the migrated schema in staging before release. Keep the ability to QUERY and reconcile already submitted operations during recovery. Do not undo a migration with `clean` or restore over a live database. If the previous application fails on the migrated schema, resume the compatible application or issue a forward corrective migration. Promote an isolated restore only under the recovery plan and after reconciling any operations accepted after the backup point.

## Retention and release evidence

Record retention periods, lawful holds and disposal ownership in the approved retention policy for raw payloads, logs, personal data, audit records, financial evidence, replicas and backups. Store normalized PSP evidence and status codes where possible. Never store signing material, Authorization headers or activation/reset tokens in logs. Audit and financial evidence remain append-only. Use a separately reviewed, scoped purge or anonymization change once the policy defines exact eligible data and proof requirements.

Attach the dispatch result, real-volume query plans, permission matrix checks, alert delivery, secret rotation verification, release/rollback compatibility, and actual restore/restart drill to the stage record. All require an execution result from the target environment before the stage can be marked complete.
