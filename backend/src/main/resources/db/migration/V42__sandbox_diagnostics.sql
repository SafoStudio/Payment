CREATE TABLE sandbox_diagnostic_runs (
  id uuid PRIMARY KEY,
  platform_entity_id uuid NOT NULL REFERENCES platform_entities(id),
  actor_id uuid NOT NULL REFERENCES users(id),
  correlation_id text,
  subject_kind text NOT NULL CHECK (subject_kind IN ('PAYMENT', 'RECONCILIATION_CASE')),
  subject_id uuid NOT NULL,
  input_facts jsonb NOT NULL,
  model text NOT NULL,
  policy_version text NOT NULL,
  started_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  finished_at timestamptz,
  outcome text CHECK (outcome IN ('PROPOSED', 'MODEL_UNAVAILABLE', 'INVALID_MODEL_RESPONSE', 'STALE_EVIDENCE')),
  proposal text CHECK (proposal IN ('CHECK_EXISTING_ATTEMPT', 'REVIEW_ACCOUNTING', 'WAIT_FOR_CUSTOMER', 'REVIEW_EVIDENCE')),
  CHECK ((outcome IS NULL) = (finished_at IS NULL)),
  CHECK (COALESCE(outcome = 'PROPOSED', false) = (proposal IS NOT NULL))
);

REVOKE ALL ON sandbox_diagnostic_runs FROM PUBLIC, app_user, app_worker;

CREATE FUNCTION sandbox_diagnostic_facts(kind text, subject uuid) RETURNS jsonb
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
    SELECT jsonb_build_object('state', p.state, 'accountingStatus', p.accounting_status,
        'reviewRequired', p.review_required, 'attemptState', a.state,
        'observation', o.outcome, 'revision', p.version, 'attemptRevision', a.version)
    INTO facts
    FROM public.payment_operations p
    LEFT JOIN LATERAL (
      SELECT id, state, version FROM public.provider_attempts
      WHERE operation_id = p.id ORDER BY attempt_number DESC LIMIT 1
    ) a ON true
    LEFT JOIN LATERAL (
      SELECT outcome FROM public.provider_attempt_observations
      WHERE attempt_id = a.id AND accepted ORDER BY attempt_version DESC LIMIT 1
    ) o ON true
    WHERE p.payment_id = subject AND p.platform_entity_id = entity AND p.environment = 'SANDBOX';
  ELSIF kind = 'RECONCILIATION_CASE' THEN
    SELECT jsonb_build_object('state', c.state, 'category', c.category,
        'code', CASE WHEN c.code IN ('UNEXPECTED_REFUND', 'UNEXPECTED_DISPUTE', 'MISSING_LOCAL',
            'AMOUNT_CURRENCY_KIND_MISMATCH', 'REFERENCE_MISMATCH', 'STATUS_MISMATCH',
            'UNPOSTED_SUCCESS', 'UNKNOWN', 'DUPLICATE_REMOTE', 'MISSING_REMOTE',
            'FUNDING_MISSING', 'FEE_NET_MISMATCH') THEN c.code ELSE 'UNKNOWN' END,
        'severity', c.severity, 'revision', c.version)
    INTO facts
    FROM public.reconciliation_cases c
    WHERE c.id = subject AND c.platform_entity_id = entity AND c.environment = 'SANDBOX';
  END IF;
  RETURN facts;
END $$;

CREATE FUNCTION start_sandbox_diagnostic(run_id uuid, kind text, subject uuid, model_name text,
    version text) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, public AS $$
DECLARE facts jsonb := public.sandbox_diagnostic_facts(kind, subject);
BEGIN
  IF facts IS NULL THEN RETURN NULL; END IF;
  INSERT INTO public.sandbox_diagnostic_runs(id, platform_entity_id, actor_id, correlation_id,
    subject_kind, subject_id, input_facts, model, policy_version)
  VALUES(run_id, current_setting('app.platform_entity_id')::uuid, public.execution_user(),
    current_setting('app.correlation_id', true), kind, subject, facts, model_name, version);
  RETURN facts;
END $$;

CREATE FUNCTION finish_sandbox_diagnostic(run_id uuid, result text, proposed_action text) RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, public AS $$
DECLARE run public.sandbox_diagnostic_runs;
BEGIN
  IF result IS NULL THEN RAISE EXCEPTION 'Diagnostic outcome required' USING ERRCODE = '23514'; END IF;
  SELECT * INTO run FROM public.sandbox_diagnostic_runs
  WHERE id = run_id AND platform_entity_id = NULLIF(current_setting('app.platform_entity_id', true), '')::uuid
    AND actor_id = public.execution_user() AND finished_at IS NULL FOR UPDATE;
  IF NOT FOUND THEN RETURN NULL; END IF;

  IF public.sandbox_diagnostic_facts(run.subject_kind, run.subject_id) IS DISTINCT FROM run.input_facts THEN
    result := 'STALE_EVIDENCE';
    proposed_action := NULL;
  END IF;
  UPDATE public.sandbox_diagnostic_runs SET outcome = result, proposal = proposed_action,
    finished_at = clock_timestamp() WHERE id = run.id;
  RETURN result;
END $$;

REVOKE ALL ON FUNCTION sandbox_diagnostic_facts(text, uuid),
  start_sandbox_diagnostic(uuid, text, uuid, text, text),
  finish_sandbox_diagnostic(uuid, text, text) FROM PUBLIC, app_user, app_worker;
GRANT EXECUTE ON FUNCTION start_sandbox_diagnostic(uuid, text, uuid, text, text),
  finish_sandbox_diagnostic(uuid, text, text) TO app_user;
