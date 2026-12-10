\set ON_ERROR_STOP on
\pset pager off
BEGIN READ ONLY;
SET LOCAL statement_timeout = '15s';
SET LOCAL lock_timeout = '1s';
SET LOCAL TIME ZONE 'UTC';

-- Set tenant context and role on a staging clone before invoking this script.
-- A NULL cursor gives the first page as in PaymentRepository. Repeat with a deep cursor.
EXPLAIN (ANALYZE, BUFFERS, SETTINGS)
SELECT * FROM payments
WHERE organization_id=:'tenant'::uuid AND environment='SANDBOX'
  AND (NULLIF(:'cursor_at','')::timestamptz IS NULL
    OR (created_at,id)<(NULLIF(:'cursor_at','')::timestamptz,NULLIF(:'cursor_id','')::uuid))
ORDER BY created_at DESC,id DESC LIMIT 51;

-- The remaining statements target the SQL inside the worker and settlement paths.
-- Reset to the separately authorized staging observer for these relations.
RESET ROLE;
EXPLAIN (ANALYZE, BUFFERS, SETTINGS)
SELECT t.id,t.service_grant_id
FROM worker_tasks t JOIN service_grants g ON g.id=t.service_grant_id
WHERE t.service_id=:'service'::uuid AND t.task_kind='SAGA'
  AND t.next_attempt_at<=statement_timestamp()
  AND (t.status='PENDING' OR t.status='LEASED' AND t.lease_until<=statement_timestamp())
  AND t.environment='SANDBOX' AND t.scope_kind='PLATFORM'
  AND t.task_type IN ('PAYMENT_EXECUTE','REFUND_EXECUTE')
  AND g.revoked_at IS NULL AND g.expires_at>statement_timestamp()
  AND g.scope_kind='PLATFORM' AND g.environment='SANDBOX' AND g.service_id=t.service_id
ORDER BY t.next_attempt_at,t.created_at,t.id LIMIT 1;

EXPLAIN (ANALYZE, BUFFERS, SETTINGS)
SELECT s.operation_id,l.local_id
FROM settlement_lines s LEFT JOIN treasury_local_operations l ON l.operation_id=s.operation_id
  AND l.provider_account_id=:'account'::uuid AND l.environment='SANDBOX'
  AND l.platform_entity_id=:'entity'::uuid
WHERE s.report_id=:'report'::uuid AND (l.operation_id IS NULL
  OR (l.amount,l.currency,l.kind) IS DISTINCT FROM (s.amount,s.currency,s.kind)
  OR (l.provider_reference IS NOT NULL AND l.provider_reference<>s.remote_reference)
  OR (s.outcome='CONFIRMED_SUCCESS' AND (l.state<>'SUCCEEDED' OR NOT l.posted))
  OR (s.outcome='FINAL_DECLINE' AND l.state NOT IN ('FAILED','DECLINED','REJECTED'))
  OR s.outcome NOT IN ('CONFIRMED_SUCCESS','FINAL_DECLINE'));

EXPLAIN (ANALYZE, BUFFERS, SETTINGS)
SELECT operation_id FROM settlement_lines WHERE report_id=:'report'::uuid
GROUP BY operation_id HAVING count(*)>1;

EXPLAIN (ANALYZE, BUFFERS, SETTINGS)
SELECT * FROM operations_health_snapshot();

SELECT relname,n_live_tup,n_dead_tup,last_analyze,last_autoanalyze
FROM pg_stat_user_tables
WHERE relname IN ('payments','worker_tasks','settlement_lines','provider_attempts','payment_support_grants');
SELECT relname,indexrelname,idx_scan,pg_relation_size(indexrelid) AS index_bytes
FROM pg_stat_user_indexes
WHERE relname IN ('payments','worker_tasks','settlement_lines','provider_attempts','payment_support_grants')
ORDER BY relname,indexrelname;
ROLLBACK;
