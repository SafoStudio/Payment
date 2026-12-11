ALTER TABLE sandbox_diagnostic_runs
  ADD COLUMN finding text CHECK (finding IN ('UNCONFIRMED_TIMEOUT', 'EXPIRED_CHECKOUT',
    'CAPTURE_NOT_POSTED', 'RECONCILIATION_GAP', 'REVIEW_REQUIRED')),
  ADD COLUMN fallback_proposal text CHECK (fallback_proposal IN ('CHECK_EXISTING_ATTEMPT',
    'REVIEW_ACCOUNTING', 'WAIT_FOR_CUSTOMER', 'REVIEW_EVIDENCE')),
  ADD CHECK (fallback_proposal IS NULL OR
    COALESCE(outcome IN ('MODEL_UNAVAILABLE', 'INVALID_MODEL_RESPONSE'), false));

CREATE OR REPLACE FUNCTION sandbox_diagnostic_facts(kind text, subject uuid) RETURNS jsonb
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, public AS $$
DECLARE
  entity uuid := NULLIF(current_setting('app.platform_entity_id', true), '')::uuid;
  facts jsonb;
BEGIN
  IF current_setting('app.actor_kind', true) IS DISTINCT FROM 'USER'
    OR public.platform_allowed(entity, 'SANDBOX', 'platform:reconciliation:read') IS NOT TRUE
  THEN
    RAISE EXCEPTION 'Sandbox diagnosis requires reconciliation access' USING ERRCODE = '42501';
  END IF;

  IF kind = 'PAYMENT' THEN
    SELECT jsonb_build_object(
        'state', p.state, 'accountingStatus', p.accounting_status, 'reviewRequired', p.review_required,
        'capturePosted', p.capture_journal_id IS NOT NULL, 'revision', p.version,
        'errorCode', CASE WHEN p.last_error_code IN ('PROVIDER_HTTP_TIMEOUT', 'MOCK_RESPONSE_LOST',
          'MOCK_CHECKOUT_EXPIRED', 'CAPTURE_POSTING_FAILED') THEN p.last_error_code END,
        'attempts', activity.attempts, 'attemptRevision', activity.revision)
    INTO facts
    FROM public.payment_operations p
    CROSS JOIN LATERAL (
      SELECT COALESCE(jsonb_agg(jsonb_build_object(
        'number', a.attempt_number, 'state', a.state, 'action', a.dispatch_action,
        'observations', COALESCE((
          SELECT jsonb_agg(jsonb_build_object('outcome', o.outcome, 'at', o.created_at,
            'errorCode', CASE WHEN o.error_code IN ('PROVIDER_HTTP_TIMEOUT', 'MOCK_RESPONSE_LOST',
              'MOCK_CHECKOUT_EXPIRED') THEN o.error_code END) ORDER BY o.attempt_version)
          FROM (
            SELECT outcome, created_at, error_code, attempt_version
            FROM public.provider_attempt_observations WHERE attempt_id = a.id AND accepted
            ORDER BY attempt_version DESC LIMIT 3
          ) o
        ), '[]'::jsonb)) ORDER BY a.attempt_number), '[]'::jsonb) AS attempts,
        jsonb_agg(a.version ORDER BY a.attempt_number) AS revision
      FROM public.provider_attempts a WHERE a.operation_id = p.id
    ) activity
    WHERE p.payment_id = subject AND p.platform_entity_id = entity AND p.environment = 'SANDBOX';
  ELSIF kind = 'RECONCILIATION_CASE' THEN
    SELECT jsonb_build_object('state', c.state, 'category', c.category,
        'code', CASE WHEN c.code IN ('UNEXPECTED_REFUND', 'UNEXPECTED_DISPUTE', 'MISSING_LOCAL',
            'AMOUNT_CURRENCY_KIND_MISMATCH', 'REFERENCE_MISMATCH', 'STATUS_MISMATCH',
            'UNPOSTED_SUCCESS', 'UNKNOWN', 'DUPLICATE_REMOTE', 'MISSING_REMOTE',
            'FUNDING_MISSING', 'FEE_NET_MISMATCH') THEN c.code ELSE 'UNKNOWN' END,
        'severity', c.severity, 'revision', c.version,
        'settlement', jsonb_build_object('reportState', r.state,
          'localAmount', local_entry.amount::text, 'localCurrency', local_entry.currency,
          'reportedAmount', report_entry.amount, 'reportedCurrency', report_entry.currency))
    INTO facts
    FROM public.reconciliation_cases c
    JOIN public.settlement_reports r ON r.id = c.report_id
      AND (r.platform_entity_id, r.environment) = (c.platform_entity_id, c.environment)
    LEFT JOIN LATERAL (
      SELECT l.amount, l.currency
      FROM public.treasury_local_operations l
      WHERE (l.local_id, l.operation_id, l.platform_entity_id, l.environment, l.provider_account_id) =
        (c.local_id, c.remote_operation_id, c.platform_entity_id, c.environment, r.provider_account_id)
      LIMIT 1
    ) local_entry ON true
    CROSS JOIN LATERAL (
      SELECT CASE WHEN count(*) = 1 THEN min(s.amount)::text END AS amount,
        CASE WHEN count(*) = 1 THEN min(s.currency) END AS currency
      FROM (
        SELECT amount, currency FROM public.settlement_lines
        WHERE report_id = r.id AND operation_id = c.remote_operation_id LIMIT 2
      ) s
    ) report_entry
    WHERE c.id = subject AND c.platform_entity_id = entity AND c.environment = 'SANDBOX';
  END IF;
  RETURN facts;
END $$;

CREATE FUNCTION finish_sandbox_diagnostic(run_id uuid, result text, proposed_action text,
    evidence_finding text, fallback_action text) RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, public AS $$
DECLARE finished text := public.finish_sandbox_diagnostic(run_id, result, proposed_action);
BEGIN
  IF finished IN ('PROPOSED', 'MODEL_UNAVAILABLE', 'INVALID_MODEL_RESPONSE') THEN
    UPDATE public.sandbox_diagnostic_runs
    SET finding = evidence_finding, fallback_proposal = fallback_action WHERE id = run_id;
  END IF;
  RETURN finished;
END $$;

REVOKE ALL ON FUNCTION finish_sandbox_diagnostic(uuid, text, text, text, text)
  FROM PUBLIC, app_user, app_worker;
GRANT EXECUTE ON FUNCTION finish_sandbox_diagnostic(uuid, text, text, text, text) TO app_user;
