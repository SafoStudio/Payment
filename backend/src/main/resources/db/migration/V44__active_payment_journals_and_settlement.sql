-- Posting, settlement and reversal serialize on the same currency book.
CREATE VIEW ledger_active_payment_journals AS
SELECT j.* FROM ledger_journals j
WHERE j.effect IN ('CAPTURE','FUNDING')
  AND NOT EXISTS (SELECT 1 FROM ledger_journals rev WHERE rev.reverses_journal_id=j.id);
REVOKE ALL ON ledger_active_payment_journals FROM PUBLIC,app_user,app_worker;

CREATE OR REPLACE FUNCTION ledger_post_event(evidence uuid, expected_effect text, fee_currency text, psp_fee numeric, hub_fee numeric) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=NULLIF(current_setting('app.platform_entity_id',true),'')::uuid;
  env text:=current_setting('app.environment',true); e public.outbox_events; p public.payments;
  b public.books; previous public.ledger_journals; current_grant public.service_grants;
  target uuid; effect_ref text; content_hash text; digits integer;
BEGIN
  IF current_setting('app.actor_kind',true) IS DISTINCT FROM 'SERVICE'
    OR public.platform_allowed(entity,env,'platform:ledger:post') IS NOT TRUE
    THEN RAISE EXCEPTION 'Ledger posting denied' USING ERRCODE='42501'; END IF;
  SELECT * INTO e FROM public.outbox_events WHERE id=evidence;
  IF NOT FOUND OR e.scope_kind<>'ORGANIZATION' OR e.environment<>env OR e.aggregate_type<>'PAYMENT' OR e.schema_version<>1
    OR e.event_type IS DISTINCT FROM 'PAYMENT_'||expected_effect||'_CONFIRMED'
    OR expected_effect NOT IN ('CAPTURE','FUNDING')
    THEN RAISE EXCEPTION 'Invalid ledger evidence' USING ERRCODE='23514'; END IF;
  SELECT * INTO p FROM public.payments WHERE id=e.aggregate_id AND organization_id=e.organization_id
    AND environment=env AND platform_entity_id=entity;
  IF NOT FOUND THEN RAISE EXCEPTION 'Ledger source outside platform scope' USING ERRCODE='42501'; END IF;
  SELECT * INTO b FROM public.books WHERE platform_entity_id=entity AND environment=env AND currency=p.currency FOR UPDATE;
  IF NOT FOUND THEN RAISE EXCEPTION 'Ledger book unavailable' USING ERRCODE='23514'; END IF;
  -- Posting writers lock book before source; retain the current grant through commit.
  SELECT * INTO STRICT p FROM public.payments src WHERE src.id=p.id FOR SHARE;
  SELECT * INTO current_grant FROM public.service_grants g
    WHERE g.id=NULLIF(current_setting('app.service_grant_id',true),'')::uuid FOR SHARE;
  IF NOT FOUND OR current_grant.expires_at<=clock_timestamp()
    OR public.platform_allowed(entity,env,'platform:ledger:post') IS NOT TRUE
    THEN RAISE EXCEPTION 'Ledger grant changed while waiting' USING ERRCODE='42501'; END IF;
  SELECT minor_units INTO digits FROM public.ledger_currencies WHERE currency=p.currency;
  IF digits IS NULL OR p.amount<=0 OR p.amount>999999999999999.9999
    OR p.amount<>round(p.amount,digits) OR psp_fee IS NULL OR hub_fee IS NULL
    OR psp_fee<0 OR hub_fee<0 OR psp_fee+hub_fee>p.amount
    OR psp_fee<>round(psp_fee,digits) OR hub_fee<>round(hub_fee,digits)
    OR (expected_effect='CAPTURE' AND psp_fee+hub_fee<>0)
    OR (expected_effect='FUNDING' AND fee_currency IS DISTINCT FROM p.currency)
    THEN RAISE EXCEPTION 'Invalid ledger money' USING ERRCODE='23514'; END IF;
  effect_ref:='payment:'||p.id::text||':'||lower(expected_effect);
  content_hash:=encode(sha256(convert_to(concat_ws('|',p.id,expected_effect,p.provider_account_id,
    p.amount::numeric(19,4)::text,psp_fee::numeric(19,4)::text,hub_fee::numeric(19,4)::text),'UTF8')),'hex');
  SELECT * INTO previous FROM public.ledger_journals WHERE payment_id=p.id AND effect=expected_effect;
  IF FOUND THEN
    IF previous.fingerprint<>content_hash
      THEN RAISE EXCEPTION 'Conflicting ledger effect' USING ERRCODE='23505'; END IF;
    RETURN previous.id;
  END IF;
  IF expected_effect='FUNDING' AND NOT EXISTS(
    SELECT 1 FROM public.ledger_active_payment_journals j WHERE j.payment_id=p.id AND j.effect='CAPTURE'
      AND j.book_id=b.id AND j.gross=p.amount AND j.provider_account_id=p.provider_account_id)
    THEN RAISE EXCEPTION 'Capture must precede funding' USING ERRCODE='23514'; END IF;
  target:=gen_random_uuid();
  INSERT INTO public.ledger_journals(id,platform_entity_id,environment,currency,book_id,organization_id,payment_id,
    merchant_provider_account_id,provider_account_id,effect,business_reference,fingerprint,evidence_event_id,
    gross,provider_fee,platform_fee,actor_id,service_grant_id,grant_version,correlation_id)
  VALUES(target,entity,env,p.currency,b.id,p.organization_id,p.id,p.merchant_provider_account_id,p.provider_account_id,
    expected_effect,effect_ref,content_hash,evidence,p.amount,psp_fee,hub_fee,
    NULLIF(current_setting('app.actor_id',true),'')::uuid,NULLIF(current_setting('app.service_grant_id',true),'')::uuid,
    NULLIF(current_setting('app.authorization_version',true),'')::bigint,
    current_setting('app.correlation_id',true));
  IF expected_effect='CAPTURE' THEN
    PERFORM public.ledger_append_line(target,1,'PSP_PENDING','DEBIT',p.amount);
    PERFORM public.ledger_append_line(target,2,'MERCHANT_PENDING','CREDIT',p.amount);
  ELSE
    PERFORM public.ledger_append_line(target,1,'PSP_AVAILABLE','DEBIT',p.amount-psp_fee);
    PERFORM public.ledger_append_line(target,2,'MERCHANT_PENDING','DEBIT',p.amount);
    PERFORM public.ledger_append_line(target,3,'PSP_PENDING','CREDIT',p.amount);
    PERFORM public.ledger_append_line(target,4,'MERCHANT_AVAILABLE','CREDIT',p.amount-psp_fee-hub_fee);
    PERFORM public.ledger_append_line(target,5,'FEE_INCOME','CREDIT',hub_fee);
  END IF;
  INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'PLATFORM',entity,entity,env,target,'LEDGER_'||expected_effect,'SUCCESS','SERVICE',
      NULLIF(current_setting('app.actor_id',true),'')::uuid,current_setting('app.correlation_id',true));
  INSERT INTO public.outbox_events(id,scope_kind,scope_id,platform_entity_id,environment,event_type,schema_version,
    aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,causation_id,payload)
    VALUES(gen_random_uuid(),'PLATFORM',entity,entity,env,'JOURNAL_POSTED',1,'JOURNAL',target,1,'SERVICE',
      NULLIF(current_setting('app.actor_id',true),'')::uuid,current_setting('app.correlation_id',true),e.id::text,
      jsonb_build_object('journalId',target,'organizationId',p.organization_id,'effect',expected_effect));
  RETURN target;
END $$;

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

CREATE OR REPLACE FUNCTION settlement_fund(report uuid, line_position integer) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_service(); r public.settlement_reports; s public.settlement_lines; l record; evidence uuid; journal uuid;
BEGIN
 SELECT * INTO r FROM public.settlement_reports WHERE id=report AND platform_entity_id=entity AND environment='SANDBOX' FOR SHARE;
 IF NOT FOUND OR r.state<>'APPROVED' OR NOT EXISTS(SELECT 1 FROM public.users u JOIN public.platform_user_roles pr ON pr.user_id=u.id AND pr.role='PLATFORM_FINANCE'
 WHERE u.id=r.approved_by AND u.status='ACTIVE' AND u.email_verified_at IS NOT NULL AND u.auth_version=r.approver_auth_version)
 THEN RAISE EXCEPTION 'Current finance settlement approval required' USING ERRCODE='42501'; END IF;
 SELECT * INTO s FROM public.settlement_lines WHERE report_id=r.id AND line_no=line_position FOR UPDATE;
 IF NOT FOUND OR s.kind<>'SALE' OR s.outcome<>'CONFIRMED_SUCCESS' THEN RAISE EXCEPTION 'Confirmed settlement sale required' USING ERRCODE='23514'; END IF;
 PERFORM 1 FROM public.books WHERE platform_entity_id=entity AND environment='SANDBOX' AND currency=s.currency FOR UPDATE;
 IF NOT FOUND THEN RAISE EXCEPTION 'Funding book unavailable' USING ERRCODE='23514'; END IF;
 SELECT * INTO l FROM public.treasury_local_operations WHERE operation_id=s.operation_id AND provider_account_id=r.provider_account_id AND platform_entity_id=entity AND environment='SANDBOX';
 IF NOT FOUND OR l.kind<>'SALE' OR NOT l.posted OR (l.amount,l.currency,l.provider_reference) IS DISTINCT FROM (s.amount,s.currency,s.remote_reference)
 OR EXISTS(SELECT 1 FROM public.settlement_lines WHERE report_id=r.id AND operation_id=s.operation_id GROUP BY operation_id HAVING count(*)>1)
 THEN RAISE EXCEPTION 'Matched posted capture required' USING ERRCODE='23514'; END IF;
 SELECT j.id,j.evidence_event_id INTO journal,evidence FROM public.ledger_journals j
 WHERE j.payment_id=l.source_payment_id AND j.effect='FUNDING';
 IF FOUND THEN
   IF NOT EXISTS (SELECT 1 FROM public.ledger_active_payment_journals j
       WHERE j.id=journal AND j.provider_fee=s.fee AND j.gross-j.provider_fee=s.net) THEN
     RAISE EXCEPTION 'Funding reversed or settlement amounts differ' USING ERRCODE='23514';
   END IF;
 ELSE
   evidence:=gen_random_uuid();
 INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
 VALUES(evidence,'ORGANIZATION',l.organization_id,l.organization_id,'SANDBOX','PAYMENT_FUNDING_CONFIRMED',1,'PAYMENT',l.source_payment_id,1,'SERVICE',
 NULLIF(current_setting('app.actor_id',true),'')::uuid,current_setting('app.correlation_id',true),jsonb_build_object('reportId',r.id,'line',line_position,'providerReference',s.remote_reference));
 journal:=public.ledger_post_funding(evidence,s.currency,s.fee);
 END IF;
 IF s.funding_journal_id IS NULL THEN
   UPDATE public.settlement_lines SET funding_event_id=evidence,funding_journal_id=journal WHERE report_id=r.id AND line_no=line_position;
   PERFORM public.treasury_audit(r.id,'SETTLEMENT_FUNDED');
 ELSIF s.funding_journal_id IS DISTINCT FROM journal THEN
   RAISE EXCEPTION 'Settlement funding link mismatch' USING ERRCODE='23514';
 END IF;
 UPDATE public.reconciliation_cases SET state='RESOLVED',version=version+1 WHERE report_id=r.id AND code='FUNDING_MISSING' AND remote_operation_id=s.operation_id AND state<>'RESOLVED';
 RETURN journal;
END $$;

CREATE OR REPLACE FUNCTION settlement_finish(report uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_service(); r public.settlement_reports;
BEGIN
 SELECT * INTO r FROM public.settlement_reports WHERE id=report AND platform_entity_id=entity AND environment='SANDBOX' FOR UPDATE;
 IF NOT FOUND OR r.imported_count<>r.expected_count THEN RAISE EXCEPTION 'Complete scoped report required' USING ERRCODE='23514'; END IF;
 IF r.state<>'IMPORTING' THEN RETURN r.id; END IF;
 INSERT INTO public.reconciliation_cases(id,report_id,organization_id,platform_entity_id,environment,category,code,severity,local_id,remote_operation_id)
 SELECT gen_random_uuid(),r.id,l.organization_id,entity,'SANDBOX','OPERATIONAL',
 CASE WHEN l.operation_id IS NULL THEN CASE WHEN s.kind='REFUND' THEN 'UNEXPECTED_REFUND' WHEN s.kind='DISPUTE' THEN 'UNEXPECTED_DISPUTE' ELSE 'MISSING_LOCAL' END
 WHEN (l.amount,l.currency,l.kind) IS DISTINCT FROM (s.amount,s.currency,s.kind) THEN 'AMOUNT_CURRENCY_KIND_MISMATCH'
 WHEN l.provider_reference IS NOT NULL AND l.provider_reference<>s.remote_reference THEN 'REFERENCE_MISMATCH'
 WHEN s.outcome='CONFIRMED_SUCCESS' AND l.state<>'SUCCEEDED' THEN 'STATUS_MISMATCH'
 WHEN s.outcome='CONFIRMED_SUCCESS' AND NOT l.posted THEN 'UNPOSTED_SUCCESS'
 WHEN s.outcome='FINAL_DECLINE' AND l.state NOT IN ('FAILED','DECLINED','REJECTED') THEN 'STATUS_MISMATCH'
 ELSE 'UNKNOWN' END,'CRITICAL',l.local_id,s.operation_id
 FROM public.settlement_lines s LEFT JOIN public.treasury_local_operations l ON l.operation_id=s.operation_id AND l.provider_account_id=r.provider_account_id AND l.environment='SANDBOX' AND l.platform_entity_id=entity
 WHERE s.report_id=r.id AND (l.operation_id IS NULL OR (l.amount,l.currency,l.kind) IS DISTINCT FROM (s.amount,s.currency,s.kind)
 OR (l.provider_reference IS NOT NULL AND l.provider_reference<>s.remote_reference)
 OR (s.outcome='CONFIRMED_SUCCESS' AND (l.state<>'SUCCEEDED' OR NOT l.posted))
 OR (s.outcome='FINAL_DECLINE' AND l.state NOT IN ('FAILED','DECLINED','REJECTED')) OR s.outcome NOT IN ('CONFIRMED_SUCCESS','FINAL_DECLINE')) ON CONFLICT DO NOTHING;
 INSERT INTO public.reconciliation_cases(id,report_id,platform_entity_id,environment,category,code,severity,remote_operation_id)
 SELECT gen_random_uuid(),r.id,entity,'SANDBOX','SETTLEMENT','DUPLICATE_REMOTE','CRITICAL',operation_id FROM public.settlement_lines WHERE report_id=r.id GROUP BY operation_id HAVING count(*)>1 ON CONFLICT DO NOTHING;
 INSERT INTO public.reconciliation_cases(id,report_id,organization_id,platform_entity_id,environment,category,code,severity,local_id,remote_operation_id)
 SELECT gen_random_uuid(),r.id,l.organization_id,entity,'SANDBOX','OPERATIONAL','MISSING_REMOTE','WARNING',l.local_id,l.operation_id FROM public.treasury_local_operations l
 WHERE l.provider_account_id=r.provider_account_id AND l.platform_entity_id=entity AND l.environment='SANDBOX'
 AND extract(epoch FROM l.created_at)*1000>=r.period_from AND extract(epoch FROM l.created_at)*1000<r.period_until
 AND l.state NOT IN ('READY','REQUESTED','CANCELLED') AND NOT EXISTS(SELECT 1 FROM public.settlement_lines s WHERE s.report_id=r.id AND s.operation_id=l.operation_id) ON CONFLICT DO NOTHING;
 INSERT INTO public.settlement_batches(report_id,currency,sale_count,gross,fees,net,refunds,payouts,transfers)
 SELECT r.id,currency,count(*) FILTER(WHERE kind='SALE'),COALESCE(sum(amount) FILTER(WHERE kind='SALE'),0),COALESCE(sum(fee) FILTER(WHERE kind='SALE'),0),
 COALESCE(sum(net) FILTER(WHERE kind='SALE'),0),COALESCE(sum(amount) FILTER(WHERE kind='REFUND'),0),COALESCE(sum(amount) FILTER(WHERE kind='PAYOUT'),0),COALESCE(sum(amount) FILTER(WHERE kind='TRANSFER'),0)
 FROM public.settlement_lines WHERE report_id=r.id AND outcome='CONFIRMED_SUCCESS' GROUP BY currency;
 INSERT INTO public.reconciliation_cases(id,report_id,organization_id,platform_entity_id,environment,category,code,severity,local_id,remote_operation_id)
 SELECT gen_random_uuid(),r.id,l.organization_id,entity,'SANDBOX','SETTLEMENT','FUNDING_MISSING','WARNING',l.local_id,l.operation_id
 FROM public.settlement_lines s JOIN public.treasury_local_operations l ON l.operation_id=s.operation_id AND l.kind='SALE' AND l.provider_account_id=r.provider_account_id AND l.platform_entity_id=entity AND l.environment='SANDBOX'
 WHERE s.report_id=r.id AND s.kind='SALE' AND s.outcome='CONFIRMED_SUCCESS' AND l.posted AND (s.amount,s.currency)=(l.amount,l.currency)
 AND NOT EXISTS(SELECT 1 FROM public.ledger_active_payment_journals j WHERE j.payment_id=l.source_payment_id AND j.effect='FUNDING') ON CONFLICT DO NOTHING;
 INSERT INTO public.reconciliation_cases(id,report_id,organization_id,platform_entity_id,environment,category,code,severity,local_id,remote_operation_id)
 SELECT gen_random_uuid(),r.id,l.organization_id,entity,'SANDBOX','SETTLEMENT','FEE_NET_MISMATCH','CRITICAL',l.local_id,l.operation_id
 FROM public.settlement_lines s JOIN public.treasury_local_operations l ON l.operation_id=s.operation_id AND l.kind='SALE' AND l.provider_account_id=r.provider_account_id AND l.platform_entity_id=entity AND l.environment='SANDBOX'
 JOIN public.ledger_active_payment_journals j ON j.payment_id=l.source_payment_id AND j.effect='FUNDING'
 WHERE s.report_id=r.id AND (j.provider_fee<>s.fee OR j.gross-j.provider_fee<>s.net) ON CONFLICT DO NOTHING;
 UPDATE public.settlement_reports SET state='REVIEW' WHERE id=r.id;
 PERFORM public.treasury_audit(r.id,'SETTLEMENT_IMPORTED'); RETURN r.id;
END $$;

CREATE OR REPLACE FUNCTION reconciliation_refresh(exception uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_service(); c public.reconciliation_cases; r public.settlement_reports; s public.settlement_lines; l record;
BEGIN
 SELECT * INTO c FROM public.reconciliation_cases WHERE id=exception AND platform_entity_id=entity AND environment='SANDBOX' FOR UPDATE;
 IF NOT FOUND OR c.code NOT IN ('STATUS_MISMATCH','UNPOSTED_SUCCESS','UNKNOWN','FUNDING_MISSING')
 THEN RAISE EXCEPTION 'Exception requires independent investigation' USING ERRCODE='23514'; END IF;
 SELECT * INTO STRICT r FROM public.settlement_reports WHERE id=c.report_id;
 SELECT * INTO s FROM public.settlement_lines WHERE report_id=r.id AND operation_id=c.remote_operation_id;
 SELECT * INTO l FROM public.treasury_local_operations WHERE local_id=c.local_id AND operation_id=c.remote_operation_id AND platform_entity_id=entity AND environment='SANDBOX' AND provider_account_id=r.provider_account_id;
 IF NOT FOUND OR s.operation_id IS NULL OR (l.amount,l.currency,l.provider_reference) IS DISTINCT FROM (s.amount,s.currency,s.remote_reference)
 OR NOT ((s.outcome='CONFIRMED_SUCCESS' AND l.state='SUCCEEDED' AND l.posted) OR (s.outcome='FINAL_DECLINE' AND l.state IN ('FAILED','DECLINED','REJECTED')))
 OR (c.code='FUNDING_MISSING' AND NOT EXISTS(SELECT 1 FROM public.ledger_active_payment_journals WHERE payment_id=l.source_payment_id AND effect='FUNDING'))
 THEN RAISE EXCEPTION 'Discrepancy is still present' USING ERRCODE='23514'; END IF;
 UPDATE public.reconciliation_cases SET state='RESOLVED',version=version+1 WHERE id=c.id AND state<>'RESOLVED';
 PERFORM public.treasury_audit(c.id,'RECONCILIATION_RESOLVED'); RETURN c.id;
END $$;
