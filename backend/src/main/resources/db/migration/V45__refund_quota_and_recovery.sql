CREATE OR REPLACE FUNCTION ledger_reverse(approval uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE request jsonb; a public.ledger_approvals; original public.ledger_journals; previous public.ledger_journals;
  journal uuid; affected record; current_balance numeric; delta numeric; held numeric;
BEGIN
  request:=public.ledger_checked_approval(approval,'platform:ledger:repair');
  IF request->>'operation'<>'REVERSE' THEN RAISE EXCEPTION 'Repair approval required' USING ERRCODE='23514'; END IF;
  SELECT * INTO STRICT a FROM public.ledger_approvals WHERE id=approval;
  SELECT * INTO STRICT original FROM public.ledger_journals WHERE id=(request->>'originalJournalId')::uuid;
  SELECT * INTO previous FROM public.ledger_journals WHERE reverses_journal_id=original.id;
  IF FOUND THEN
    IF previous.approval_id<>a.id THEN RAISE EXCEPTION 'Original already reversed' USING ERRCODE='23505'; END IF;
    RETURN previous.id;
  END IF;
  IF original.effect='CAPTURE' AND EXISTS (
    SELECT 1 FROM public.ledger_active_payment_journals
    WHERE payment_id=original.payment_id AND effect='FUNDING'
  ) THEN RAISE EXCEPTION 'Reverse funding before capture' USING ERRCODE='23514'; END IF;
  IF original.effect='CAPTURE' AND EXISTS (
    SELECT 1 FROM public.refund_amounts(original.payment_id)
    WHERE refunded>0 OR reserved>0
  ) THEN RAISE EXCEPTION 'Capture has outstanding or completed refunds' USING ERRCODE='23514'; END IF;
  FOR affected IN SELECT e.account_id,ac.account_kind,ac.provider_account_id,
    sum(CASE WHEN (ac.account_kind IN ('MERCHANT_PENDING','MERCHANT_AVAILABLE','MERCHANT_RISK_RESERVED',
      'MERCHANT_REFUND_RESERVED','MERCHANT_PAYOUT_RESERVED','FEE_INCOME'))=(e.side='CREDIT') THEN -e.amount ELSE e.amount END) AS adjustment
    FROM public.ledger_entries e JOIN public.ledger_accounts ac ON ac.id=e.account_id
    WHERE e.journal_id=original.id GROUP BY e.account_id,ac.account_kind,ac.provider_account_id LOOP
    SELECT COALESCE(sum(CASE WHEN (affected.account_kind IN ('MERCHANT_PENDING','MERCHANT_AVAILABLE','MERCHANT_RISK_RESERVED',
      'MERCHANT_REFUND_RESERVED','MERCHANT_PAYOUT_RESERVED','FEE_INCOME'))=(e.side='CREDIT') THEN e.amount ELSE -e.amount END),0)
      INTO current_balance FROM public.ledger_entries e WHERE e.account_id=affected.account_id;
    IF current_balance+affected.adjustment<0 THEN RAISE EXCEPTION 'Repair would overdraw an account' USING ERRCODE='23514'; END IF;
    IF affected.account_kind='PSP_AVAILABLE' THEN
      SELECT COALESCE(sum(r.amount),0) INTO held FROM public.ledger_reservations r
        WHERE r.book_id=original.book_id AND r.provider_account_id=affected.provider_account_id AND r.state IN ('OPEN','UNKNOWN');
      IF current_balance+affected.adjustment<held THEN RAISE EXCEPTION 'Repair would consume reserved source funding' USING ERRCODE='23514'; END IF;
    END IF;
  END LOOP;
  journal:=public.ledger_contract_journal(request,'REVERSAL',original.evidence_event_id,a.id,NULL,original.id);
  INSERT INTO public.ledger_entries(journal_id,line_no,platform_entity_id,environment,currency,book_id,account_id,organization_id,side,amount)
    SELECT journal,line_no,platform_entity_id,environment,currency,book_id,account_id,organization_id,
      CASE side WHEN 'DEBIT' THEN 'CREDIT' ELSE 'DEBIT' END,amount FROM public.ledger_entries WHERE journal_id=original.id;
  PERFORM public.ledger_contract_audit(journal,a.evidence_event_id);
  RETURN journal;
END $$;

CREATE OR REPLACE FUNCTION refund_cancel_request(refund uuid) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid:=NULLIF(current_setting('app.organization_id',true),'')::uuid;env text:=current_setting('app.environment',true);
  kind text:=current_setting('app.actor_kind',true);actor uuid:=NULLIF(current_setting('app.actor_id',true),'')::uuid;
  r public.refunds;q public.refund_requests; owner_recovery boolean:=false;
BEGIN
  IF kind IS NULL OR kind NOT IN ('USER','API_KEY') OR public.tenant_allowed(org,env,'org:refund:request') IS NOT TRUE THEN
    RAISE EXCEPTION 'Refund cancellation denied' USING ERRCODE='42501'; END IF;
  IF kind='API_KEY' THEN PERFORM public.merchant_command_key('org:refund:request'); END IF;
  SELECT * INTO r FROM public.refunds WHERE id=refund AND organization_id=org AND environment=env;
  IF NOT FOUND THEN RAISE EXCEPTION 'Refund unavailable' USING ERRCODE='42501'; END IF;
  PERFORM 1 FROM public.books WHERE platform_entity_id=r.platform_entity_id AND environment=r.environment AND currency=r.currency FOR UPDATE;
  PERFORM 1 FROM public.payments WHERE id=r.payment_id FOR UPDATE;
  SELECT * INTO STRICT r FROM public.refunds WHERE id=refund FOR UPDATE;
  SELECT * INTO q FROM public.refund_requests WHERE id=refund FOR SHARE;
  IF NOT FOUND OR (kind='API_KEY' AND COALESCE(q.maker_kind,'USER')<>'API_KEY') THEN
    RAISE EXCEPTION 'Current request cancellation authority required' USING ERRCODE='42501'; END IF;
  IF kind='USER' AND COALESCE(q.maker_kind,'USER')='USER' AND q.requested_by<>public.execution_user() THEN
    PERFORM 1 FROM public.organization_memberships
      WHERE organization_id=org AND user_id=public.execution_user() AND role='OWNER' AND status='ACTIVE' FOR SHARE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Owner required for orphaned refund' USING ERRCODE='42501'; END IF;
    IF EXISTS (SELECT 1 FROM public.users u JOIN public.organization_memberships m ON m.user_id=u.id
      WHERE u.id=q.requested_by AND u.status='ACTIVE' AND u.email_verified_at IS NOT NULL
        AND m.organization_id=org AND m.status='ACTIVE'
        AND (m.role IN ('OWNER','ADMIN','FINANCE') OR env='SANDBOX' AND m.role='DEVELOPER') FOR SHARE OF u,m)
    THEN RAISE EXCEPTION 'Active maker retains cancellation authority' USING ERRCODE='42501'; END IF;
    owner_recovery:=true;
  END IF;
  IF EXISTS(SELECT 1 FROM public.ledger_reservations WHERE id=q.approval_id) THEN
    RAISE EXCEPTION 'Reserved funds cannot be cancelled by a merchant request' USING ERRCODE='23514'; END IF;
  IF r.status='CANCELLED' THEN RETURN false; END IF;
  IF r.status NOT IN ('REQUESTED','APPROVED') OR r.accounting_status<>'NOT_REQUIRED' THEN
    RAISE EXCEPTION 'Refund already progressed' USING ERRCODE='23514'; END IF;
  UPDATE public.refunds SET status='CANCELLED',version=version+1 WHERE id=refund;
  INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
    VALUES(gen_random_uuid(),'ORGANIZATION',org,org,env,'REFUND_REQUEST_CANCELLED',1,'REFUND',refund,r.version+1,kind,actor,current_setting('app.correlation_id',true),jsonb_build_object('refundId',refund));
  INSERT INTO public.audit_log(id,scope_kind,scope_id,organization_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'ORGANIZATION',org,org,env,refund,CASE WHEN owner_recovery THEN 'ORPHANED_REFUND_CANCELLED' ELSE 'REFUND_REQUEST_CANCELLED' END,'QUOTA_RELEASED',kind,actor,current_setting('app.correlation_id',true));
  RETURN true;
END $$;

CREATE OR REPLACE FUNCTION refund_resume(operation uuid) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE o public.refund_operations;t public.worker_tasks;g public.service_grants;
BEGIN
  SELECT * INTO o FROM public.refund_operations WHERE id=operation;
  IF NOT FOUND OR current_setting('app.actor_kind',true) IS DISTINCT FROM 'SERVICE'
    OR public.platform_allowed(o.platform_entity_id,o.environment,'platform:refund:execute') IS NOT TRUE
    THEN RAISE EXCEPTION 'Refund recovery denied' USING ERRCODE='42501'; END IF;
  SELECT * INTO t FROM public.worker_tasks WHERE aggregate_id=operation AND task_type='REFUND_EXECUTE' AND status='DEAD'
    AND service_id=NULLIF(current_setting('app.actor_id',true),'')::uuid
    FOR UPDATE;
  IF NOT FOUND THEN RETURN false; END IF;
  SELECT * INTO g FROM public.service_grants WHERE id=NULLIF(current_setting('app.service_grant_id',true),'')::uuid FOR SHARE;
  IF NOT FOUND OR g.expires_at<=clock_timestamp() OR g.revoked_at IS NOT NULL
    OR public.platform_allowed(o.platform_entity_id,o.environment,'platform:refund:execute') IS NOT TRUE
    THEN RAISE EXCEPTION 'Current refund recovery grant required' USING ERRCODE='42501'; END IF;
  IF g.id<>t.service_grant_id THEN
    PERFORM 1 FROM public.service_grants WHERE id=t.service_grant_id
      AND (revoked_at IS NOT NULL OR expires_at<=clock_timestamp()) FOR SHARE;
    IF NOT FOUND OR g.service_id<>t.service_id OR g.platform_entity_id IS DISTINCT FROM t.platform_entity_id
      OR g.environment<>t.environment OR NOT g.permissions @>
        ARRAY['platform:refund:execute','platform:task:execute','platform:ledger:post','platform:provider_secret:execute']::text[]
    THEN RAISE EXCEPTION 'Valid replacement refund worker grant required' USING ERRCODE='42501'; END IF;
  END IF;
  UPDATE public.worker_tasks SET service_grant_id=g.id,status='PENDING',next_attempt_at=clock_timestamp(),last_error_code=NULL WHERE id=t.id;
  INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'PLATFORM',o.platform_entity_id,o.platform_entity_id,o.environment,o.refund_id,'REFUND_RECOVERY_REQUESTED','SUCCESS','SERVICE',t.service_id,current_setting('app.correlation_id',true));
  RETURN true;
END $$;
