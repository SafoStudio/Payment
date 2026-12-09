-- Concurrency and dispatch quotas are shared across queue entry points and service grants.
CREATE TABLE provider_execution_rate_windows (
  provider_account_id uuid PRIMARY KEY REFERENCES provider_accounts(id) ON DELETE CASCADE,
  max_claims integer NOT NULL DEFAULT 60 CHECK(max_claims BETWEEN 1 AND 10000),
  window_seconds integer NOT NULL DEFAULT 1 CHECK(window_seconds BETWEEN 1 AND 3600),
  window_started_at timestamptz NOT NULL DEFAULT '-infinity',
  claims_used integer NOT NULL DEFAULT 0 CHECK(claims_used BETWEEN 0 AND 10000)
);

REVOKE ALL ON TABLE provider_execution_rate_windows FROM PUBLIC,app_user,app_worker;

CREATE INDEX ix_provider_execution_leases ON worker_tasks(lease_until,task_type,aggregate_id)
  WHERE environment='SANDBOX' AND status='LEASED'
    AND task_type IN ('PAYMENT_EXECUTE','REFUND_EXECUTE') AND current_step<>'ACCOUNTING';

CREATE FUNCTION provider_execution_has_capacity(account uuid) RETURNS boolean
LANGUAGE sql VOLATILE STRICT SET search_path=pg_catalog,public AS $$
  SELECT count(*)<4 AND NOT EXISTS (
    SELECT 1 FROM public.provider_execution_rate_windows w
    WHERE w.provider_account_id=account AND w.claims_used>=w.max_claims
      AND w.window_started_at+make_interval(secs=>w.window_seconds)>clock_timestamp()
  ) FROM (
    SELECT 1
    FROM public.worker_tasks t
    LEFT JOIN public.payment_operations p ON t.task_type='PAYMENT_EXECUTE' AND p.id=t.aggregate_id
    LEFT JOIN public.refund_operations r ON t.task_type='REFUND_EXECUTE' AND r.id=t.aggregate_id
    WHERE t.environment='SANDBOX' AND t.status='LEASED' AND t.lease_until>clock_timestamp()
      AND t.task_type IN ('PAYMENT_EXECUTE','REFUND_EXECUTE') AND t.current_step<>'ACCOUNTING'
      AND COALESCE(p.provider_account_id,r.provider_account_id)=account
    LIMIT 4
  ) active
$$;

-- Consume only after grant validation, under the same per-account lock as the lease claim.
CREATE FUNCTION provider_execution_take_quota(account uuid) RETURNS boolean
LANGUAGE plpgsql STRICT SET search_path=pg_catalog,public AS $$
DECLARE claimed_at timestamptz:=clock_timestamp();
BEGIN
  INSERT INTO public.provider_execution_rate_windows AS w(provider_account_id,window_started_at,claims_used)
    VALUES(account,claimed_at,1)
  ON CONFLICT(provider_account_id) DO UPDATE SET
    window_started_at=CASE WHEN w.window_started_at+make_interval(secs=>w.window_seconds)<=claimed_at
      THEN claimed_at ELSE w.window_started_at END,
    claims_used=CASE WHEN w.window_started_at+make_interval(secs=>w.window_seconds)<=claimed_at
      THEN 1 ELSE w.claims_used+1 END
  WHERE w.claims_used<w.max_claims
    OR w.window_started_at+make_interval(secs=>w.window_seconds)<=claimed_at;
  RETURN FOUND;
END $$;

CREATE FUNCTION claim_execution_queue_task(service uuid,kind text,seconds integer,merchant_only boolean)
RETURNS TABLE(id uuid,scope_kind varchar,scope_id uuid,environment varchar,task_kind varchar,
  task_type varchar,aggregate_id uuid,service_grant_id uuid,service_id uuid,
  grant_version bigint,permissions text[],correlation_id varchar,causation_id varchar,
  lease_token uuid,lease_until timestamptz,fence bigint)
LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$
DECLARE candidate record; claim_grant public.service_grants; skipped_accounts uuid[]:='{}';
BEGIN
  IF seconds IS NULL OR seconds<1 OR seconds>300 OR kind IS NULL OR kind NOT IN ('SAGA','OUTBOX')
    OR (merchant_only AND kind<>'SAGA') THEN
    RAISE EXCEPTION 'Invalid execution queue claim' USING ERRCODE='22023'; END IF;
  IF NOT EXISTS(SELECT 1 FROM public.worker_assignments a WHERE a.login_role=session_user AND a.service_id=service) THEN
    RETURN;
  END IF;

  LOOP
    SELECT t.id,t.service_grant_id,account.id AS provider_account_id INTO candidate
    FROM public.worker_tasks t
    JOIN public.service_grants g ON g.id=t.service_grant_id
    LEFT JOIN public.payment_operations p ON t.task_type='PAYMENT_EXECUTE' AND p.id=t.aggregate_id
    LEFT JOIN public.refund_operations r ON t.task_type='REFUND_EXECUTE' AND r.id=t.aggregate_id
    CROSS JOIN LATERAL (
      SELECT CASE WHEN t.environment='SANDBOX' AND t.current_step<>'ACCOUNTING'
        THEN COALESCE(p.provider_account_id,r.provider_account_id) END AS id
    ) account
    WHERE t.service_id=service AND t.task_kind=kind AND t.next_attempt_at<=clock_timestamp()
      AND (t.status='PENDING' OR t.status='LEASED' AND t.lease_until<=clock_timestamp())
      AND g.revoked_at IS NULL AND g.expires_at>clock_timestamp()
      AND (t.scope_kind='PLATFORM' OR EXISTS(SELECT 1 FROM public.organizations o WHERE o.id=t.organization_id AND o.status='ACTIVE'))
      AND (NOT merchant_only OR (t.environment='SANDBOX' AND t.scope_kind='PLATFORM'
        AND g.scope_kind='PLATFORM' AND g.environment='SANDBOX' AND g.service_id=service
        AND t.task_type IN ('PAYMENT_EXECUTE','REFUND_EXECUTE')))
      AND CASE WHEN account.id IS NULL THEN true
        WHEN account.id=ANY(skipped_accounts) THEN false
        ELSE public.provider_execution_has_capacity(account.id) END
    ORDER BY t.next_attempt_at,t.created_at,t.id LIMIT 1 FOR UPDATE OF t SKIP LOCKED;
    IF NOT FOUND THEN RETURN; END IF;

    IF candidate.provider_account_id IS NULL THEN EXIT; END IF;
    -- The second capacity read must see leases committed by the previous holder of the lock.
    IF current_setting('transaction_isolation') NOT IN ('read committed','read uncommitted') THEN
      RAISE EXCEPTION 'Provider queue claims require read committed isolation' USING ERRCODE='25000';
    END IF;
    IF pg_try_advisory_xact_lock(hashtextextended(candidate.provider_account_id::text,33)) THEN
      IF public.provider_execution_has_capacity(candidate.provider_account_id) THEN EXIT; END IF;
    END IF;
    skipped_accounts:=array_append(skipped_accounts,candidate.provider_account_id);
  END LOOP;

  SELECT * INTO claim_grant FROM public.service_grants g WHERE g.id=candidate.service_grant_id FOR SHARE;
  IF NOT FOUND OR claim_grant.revoked_at IS NOT NULL OR claim_grant.expires_at<=clock_timestamp()
    OR (merchant_only AND (claim_grant.scope_kind<>'PLATFORM' OR claim_grant.environment<>'SANDBOX'
      OR claim_grant.service_id<>service)) THEN RETURN; END IF;

  IF candidate.provider_account_id IS NOT NULL
    AND NOT public.provider_execution_take_quota(candidate.provider_account_id) THEN RETURN; END IF;

  RETURN QUERY WITH claimed AS (
    UPDATE public.worker_tasks t SET status='LEASED',lease_token=gen_random_uuid(),lease_until=clock_timestamp()+make_interval(secs=>seconds),
      fence=t.fence+1,attempts=t.attempts+1 WHERE t.id=candidate.id RETURNING t.*)
    SELECT t.id,t.scope_kind,t.scope_id,t.environment,t.task_kind,t.task_type,t.aggregate_id,
      g.id,g.service_id,g.version,g.permissions,t.correlation_id,t.causation_id,t.lease_token,t.lease_until,t.fence
    FROM claimed t JOIN public.service_grants g ON g.id=t.service_grant_id;
END $$;

REVOKE ALL ON FUNCTION provider_execution_has_capacity(uuid),provider_execution_take_quota(uuid),
  claim_execution_queue_task(uuid,text,integer,boolean)
  FROM PUBLIC,app_user,app_worker;

CREATE OR REPLACE FUNCTION claim_worker_task(service uuid,kind text,seconds integer)
RETURNS TABLE(id uuid,scope_kind varchar,scope_id uuid,environment varchar,task_kind varchar,
  task_type varchar,aggregate_id uuid,service_grant_id uuid,service_id uuid,
  grant_version bigint,permissions text[],correlation_id varchar,causation_id varchar,
  lease_token uuid,lease_until timestamptz,fence bigint)
LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT * FROM public.claim_execution_queue_task($1,$2,$3,false)
$$;

CREATE OR REPLACE FUNCTION claim_merchant_execution_task(service uuid,kind text,seconds integer)
RETURNS TABLE(id uuid,scope_kind varchar,scope_id uuid,environment varchar,task_kind varchar,
  task_type varchar,aggregate_id uuid,service_grant_id uuid,service_id uuid,
  grant_version bigint,permissions text[],correlation_id varchar,causation_id varchar,
  lease_token uuid,lease_until timestamptz,fence bigint)
LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT * FROM public.claim_execution_queue_task($1,$2,$3,true)
$$;
