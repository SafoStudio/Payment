-- Explicit low-cardinality operational metrics. The runtime can see no rows or identifiers.
CREATE FUNCTION operations_health_snapshot() RETURNS TABLE(metric text,value double precision)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT 'queue_lag_seconds',COALESCE(EXTRACT(epoch FROM statement_timestamp()-min(next_attempt_at)),0)::double precision
    FROM public.worker_tasks WHERE environment='SANDBOX' AND next_attempt_at<=statement_timestamp()
      AND (status='PENDING' OR (status='LEASED' AND lease_until<=statement_timestamp()))
  UNION ALL SELECT 'unknown_payments',count(*)::double precision FROM public.payment_operations
    WHERE environment='SANDBOX' AND state='UNKNOWN'
  UNION ALL SELECT 'unknown_refunds',count(*)::double precision FROM public.refunds
    WHERE environment='SANDBOX' AND status='UNKNOWN'
  UNION ALL SELECT 'accounting_exceptions',(
    (SELECT count(*) FROM public.payment_operations WHERE environment='SANDBOX' AND accounting_status='EXCEPTION')
    +(SELECT count(*) FROM public.worker_tasks WHERE environment='SANDBOX'
      AND task_type='REFUND_EXECUTE' AND last_error_code='REFUND_POSTING_FAILED'))::double precision
  UNION ALL SELECT 'dead_webhook_deliveries',count(*)::double precision
    FROM public.merchant_webhook_deliveries WHERE environment='SANDBOX' AND state='DEAD'
  UNION ALL SELECT 'open_reconciliation_cases',count(*)::double precision
    FROM public.reconciliation_cases WHERE environment='SANDBOX' AND state<>'RESOLVED'
  UNION ALL SELECT 'saturated_provider_accounts',count(*)::double precision FROM (
    SELECT account_id FROM (
      SELECT COALESCE(p.provider_account_id,r.provider_account_id) AS account_id
      FROM public.worker_tasks t
      LEFT JOIN public.payment_operations p ON t.task_type='PAYMENT_EXECUTE' AND p.id=t.aggregate_id
      LEFT JOIN public.refund_operations r ON t.task_type='REFUND_EXECUTE' AND r.id=t.aggregate_id
      WHERE t.environment='SANDBOX' AND t.status='LEASED' AND t.lease_until>statement_timestamp()
        AND t.task_type IN ('PAYMENT_EXECUTE','REFUND_EXECUTE') AND t.current_step<>'ACCOUNTING'
      GROUP BY 1 HAVING count(*)>=4
    ) active
    UNION SELECT w.provider_account_id FROM public.provider_execution_rate_windows w
    JOIN public.provider_accounts p ON p.id=w.provider_account_id AND p.environment='SANDBOX'
    WHERE w.claims_used>=w.max_claims
      AND w.window_started_at+make_interval(secs=>w.window_seconds)>statement_timestamp()
  ) accounts WHERE account_id IS NOT NULL
$$;
REVOKE ALL ON FUNCTION operations_health_snapshot() FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION operations_health_snapshot() TO app_user;
