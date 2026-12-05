-- Forward fixes discovered by the stage 12 integration tests. V1-V26 remain immutable.
CREATE FUNCTION treasury_source(account uuid) RETURNS TABLE(account_id uuid,adapter text)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
 PERFORM public.provider_execute_authorize(account,'REPORT');
 RETURN QUERY SELECT a.id,p.adapter_key::text FROM public.provider_accounts a JOIN public.providers p ON p.id=a.provider_id WHERE a.id=account;
END $$;
REVOKE ALL ON FUNCTION treasury_source(uuid) FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION treasury_source(uuid) TO app_user;
ALTER TABLE treasury_holds ADD CHECK(amount<=999999999999999.9999);
ALTER TABLE treasury_recoveries ADD CHECK(amount<=999999999999999.9999);
ALTER TABLE settlement_lines ADD CHECK(amount<=999999999999999.9999);
ALTER TABLE treasury_policies ADD CHECK(minimum_liquidity<=999999999999999.9999 AND maximum_payout<=999999999999999.9999);

CREATE OR REPLACE FUNCTION payout_request(binding uuid, destination uuid, money_amount numeric, money_currency text, reference text, request_reason text) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid:=public.treasury_tenant('org:payout:request'); b public.merchant_provider_accounts; d public.payout_destinations;
 p public.payout_requests; target uuid:=gen_random_uuid(); evidence uuid:=gen_random_uuid(); m public.organization_memberships; digits integer;
BEGIN
 IF money_amount IS NULL OR money_amount<=0 OR money_amount>999999999999999.9999 OR reference IS NULL OR length(reference) NOT BETWEEN 1 AND 100
 OR request_reason IS NULL OR length(btrim(request_reason)) NOT BETWEEN 1 AND 500 THEN RAISE EXCEPTION 'Invalid payout request' USING ERRCODE='22023'; END IF;
 SELECT minor_units INTO digits FROM public.ledger_currencies WHERE currency=money_currency;
 IF digits IS NULL OR money_amount<>round(money_amount,digits) THEN RAISE EXCEPTION 'Invalid money precision' USING ERRCODE='22023'; END IF;
 SELECT * INTO b FROM public.merchant_provider_accounts WHERE id=binding AND organization_id=org AND environment='SANDBOX' FOR UPDATE;
 IF NOT FOUND THEN RAISE EXCEPTION 'Own binding required' USING ERRCODE='42501'; END IF;
 SELECT * INTO p FROM public.payout_requests WHERE organization_id=org AND environment='SANDBOX' AND request_reference=reference;
 IF FOUND THEN
 IF (p.binding_id,p.destination_id,p.amount,p.currency,p.reason) IS DISTINCT FROM (binding,destination,money_amount,money_currency,request_reason)
 THEN RAISE EXCEPTION 'Payout reference conflict' USING ERRCODE='23505'; END IF; RETURN p.id; END IF;
 SELECT * INTO d FROM public.payout_destinations WHERE id=destination AND organization_id=org AND binding_id=binding AND environment='SANDBOX' FOR SHARE;
 IF NOT FOUND OR d.state<>'VERIFIED' OR d.currency<>money_currency THEN RAISE EXCEPTION 'Verified destination required' USING ERRCODE='42501'; END IF;
 SELECT * INTO STRICT m FROM public.organization_memberships WHERE organization_id=org AND user_id=public.execution_user();
 INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
 VALUES(evidence,'ORGANIZATION',org,org,'SANDBOX','LEDGER_RESERVATION_REQUESTED',1,'MERCHANT_PROVIDER_ACCOUNT',binding,(SELECT COALESCE(max(aggregate_version),0)+1 FROM public.outbox_events WHERE scope_kind='ORGANIZATION' AND scope_id=org AND environment='SANDBOX' AND aggregate_type='MERCHANT_PROVIDER_ACCOUNT' AND aggregate_id=binding AND event_type='LEDGER_RESERVATION_REQUESTED'),'USER',public.execution_user(),current_setting('app.correlation_id',true),
 jsonb_build_object('kind','PAYOUT','amount',money_amount::text,'currency',money_currency,'requestReference',reference,'reason',request_reason,
 'authenticationVersion',current_setting('app.authentication_version',true),'membershipVersion',m.version,'payoutId',target));
 INSERT INTO public.payout_requests(id,organization_id,environment,platform_entity_id,binding_id,provider_account_id,destination_id,destination_version,beneficiary_reference,amount,currency,request_reference,reason,requested_by,evidence_id)
 VALUES(target,org,'SANDBOX',b.platform_entity_id,b.id,b.provider_account_id,d.id,d.version,d.beneficiary_reference,money_amount,money_currency,reference,request_reason,public.execution_user(),evidence);
 PERFORM public.treasury_audit(target,'PAYOUT_REQUESTED',org); RETURN target;
END $$;
CREATE OR REPLACE FUNCTION payout_dispatch(payout uuid) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_service(); p public.payout_requests; action text; token uuid:=gen_random_uuid(); adapter text;
BEGIN
 SELECT * INTO p FROM public.payout_requests WHERE id=payout AND platform_entity_id=entity AND environment='SANDBOX' FOR UPDATE;
 IF FOUND AND p.state='CANCELLED' AND p.approval_id IS NOT NULL AND NOT p.posted THEN RETURN jsonb_build_object('action','RELEASE','payoutId',p.id); END IF;
 IF NOT FOUND OR p.state IN ('REQUESTED','CANCELLED') OR p.posted OR p.review_required OR p.next_attempt_at>clock_timestamp()
 OR p.lease_until>clock_timestamp() THEN RETURN NULL; END IF;
 IF p.outcome IS NOT NULL THEN RETURN jsonb_build_object('action','ACCOUNTING','payoutId',p.id); END IF;
 IF p.dispatched_at IS NULL THEN
 PERFORM public.ledger_checked_approval(p.approval_id,'platform:ledger:post'); PERFORM public.treasury_check_liquidity(p.id);
 action:='SUBMIT'; ELSE action:='QUERY'; END IF;
 SELECT c.adapter_key INTO adapter FROM public.provider_accounts a JOIN public.providers c ON c.id=a.provider_id
 JOIN public.merchant_provider_accounts b ON b.id=p.binding_id
 WHERE a.id=p.provider_account_id AND a.status='ACTIVE' AND a.status_enabled AND b.status_enabled AND b.verification_status='VERIFIED';
 IF adapter IS NULL OR adapter NOT IN ('atlas-card-mock','river-bank-mock','orbit-wallet-mock','summit-pay-mock')
 THEN RAISE EXCEPTION 'Active sandbox treasury source required' USING ERRCODE='42501'; END IF;
 UPDATE public.payout_requests SET state=CASE WHEN dispatched_at IS NULL THEN 'IN_FLIGHT' ELSE 'UNKNOWN' END,
 dispatched_at=COALESCE(dispatched_at,clock_timestamp()),lease_token=token,lease_until=clock_timestamp()+interval '30 seconds',fence=fence+1 WHERE id=p.id;
 PERFORM public.treasury_audit(p.id,'PAYOUT_'||action);
 RETURN jsonb_build_object('action',action,'payoutId',p.id,'token',token,'fence',p.fence+1,'accountId',p.provider_account_id,
 'adapter',adapter,'amount',p.amount::text,'currency',p.currency,'beneficiaryReference',p.beneficiary_reference,'providerReference',p.provider_reference);
END $$;
CREATE OR REPLACE FUNCTION ledger_reserve(approval uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE p public.payout_requests; reservation uuid;
BEGIN
 SELECT * INTO p FROM public.payout_requests WHERE approval_id=approval;
 IF FOUND THEN
 PERFORM public.treasury_service();
 IF p.state='CANCELLED' THEN RAISE EXCEPTION 'Cancelled payout' USING ERRCODE='23514'; END IF;
 PERFORM public.treasury_check_liquidity(p.id);
 END IF;
 reservation:=public.ledger_reserve_before_treasury(approval); IF p.id IS NOT NULL THEN UPDATE public.payout_requests SET state='RESERVED' WHERE id=p.id AND state='REQUESTED'; END IF; RETURN reservation;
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
 IF s.funding_journal_id IS NOT NULL THEN RETURN s.funding_journal_id; END IF;
 SELECT * INTO l FROM public.treasury_local_operations WHERE operation_id=s.operation_id AND provider_account_id=r.provider_account_id AND platform_entity_id=entity AND environment='SANDBOX';
 IF NOT FOUND OR NOT l.posted OR (l.amount,l.currency,l.provider_reference) IS DISTINCT FROM (s.amount,s.currency,s.remote_reference)
 OR EXISTS(SELECT 1 FROM public.settlement_lines WHERE report_id=r.id AND operation_id=s.operation_id GROUP BY operation_id HAVING count(*)>1)
 THEN RAISE EXCEPTION 'Matched posted capture required' USING ERRCODE='23514'; END IF;
 SELECT id,evidence_event_id INTO journal,evidence FROM public.ledger_journals WHERE payment_id=l.source_payment_id AND effect='FUNDING' AND provider_fee=s.fee AND gross-provider_fee=s.net; IF FOUND THEN UPDATE public.settlement_lines SET funding_journal_id=journal,funding_event_id=evidence WHERE report_id=r.id AND line_no=line_position; RETURN journal; END IF; evidence:=gen_random_uuid();
 INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
 VALUES(evidence,'ORGANIZATION',l.organization_id,l.organization_id,'SANDBOX','PAYMENT_FUNDING_CONFIRMED',1,'PAYMENT',l.source_payment_id,1,'SERVICE',
 NULLIF(current_setting('app.actor_id',true),'')::uuid,current_setting('app.correlation_id',true),jsonb_build_object('reportId',r.id,'line',line_position,'providerReference',s.remote_reference));
 journal:=public.ledger_post_funding(evidence,s.currency,s.fee);
 UPDATE public.settlement_lines SET funding_event_id=evidence,funding_journal_id=journal WHERE report_id=r.id AND line_no=line_position;
 UPDATE public.reconciliation_cases SET state='RESOLVED',version=version+1 WHERE report_id=r.id AND code='FUNDING_MISSING' AND remote_operation_id=s.operation_id;
 PERFORM public.treasury_audit(r.id,'SETTLEMENT_FUNDED'); RETURN journal;
END $$;
CREATE OR REPLACE FUNCTION treasury_recovery_request(refund uuid, repayment_binding uuid, repayment_amount numeric, reference text, reason_text text) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid:=public.treasury_tenant('org:payout:request'); b public.merchant_provider_accounts; r public.refunds; previous public.treasury_recoveries;
 target uuid:=gen_random_uuid(); amount numeric; currency_code text; book uuid; kind_code text; digits integer;
BEGIN
 IF reference IS NULL OR length(reference) NOT BETWEEN 1 AND 100 OR reason_text IS NULL OR length(btrim(reason_text)) NOT BETWEEN 3 AND 500
 THEN RAISE EXCEPTION 'Recovery reference/reason required' USING ERRCODE='22023'; END IF;
 IF refund IS NOT NULL THEN
 SELECT * INTO r FROM public.refunds WHERE id=refund AND organization_id=org AND environment='SANDBOX';
 IF NOT FOUND THEN RAISE EXCEPTION 'Own refund required' USING ERRCODE='42501'; END IF;
 SELECT * INTO STRICT b FROM public.merchant_provider_accounts WHERE id=r.merchant_provider_account_id;
 currency_code:=r.currency; kind_code:='REFUND_ADVANCE';
 ELSE
 SELECT * INTO b FROM public.merchant_provider_accounts WHERE id=repayment_binding AND organization_id=org AND environment='SANDBOX';
 IF NOT FOUND THEN RAISE EXCEPTION 'Own repayment binding required' USING ERRCODE='42501'; END IF;
 IF (SELECT count(DISTINCT currency) FROM public.treasury_recoveries WHERE binding_id=b.id AND kind='REFUND_ADVANCE' AND state='POSTED')<>1 THEN RAISE EXCEPTION 'Repayment binding must have one debt currency' USING ERRCODE='23514'; END IF; -- Repayment currency is selected from the binding's existing debt, never inferred from input money.
 SELECT j.currency INTO currency_code FROM public.treasury_recoveries j WHERE j.binding_id=b.id AND j.kind='REFUND_ADVANCE' AND j.state='POSTED' GROUP BY j.currency;
 IF currency_code IS NULL THEN RAISE EXCEPTION 'No repayment debt' USING ERRCODE='23514'; END IF;
 kind_code:='REPAYMENT'; END IF;
 SELECT * INTO previous FROM public.treasury_recoveries WHERE organization_id=org AND environment='SANDBOX' AND request_reference=reference;
 IF FOUND THEN
 IF previous.refund_id IS DISTINCT FROM refund OR previous.binding_id<>b.id OR previous.kind<>kind_code OR previous.reason<>reason_text
 OR (refund IS NULL AND previous.amount IS DISTINCT FROM repayment_amount) THEN RAISE EXCEPTION 'Recovery key conflict' USING ERRCODE='23505'; END IF;
 RETURN previous.id; END IF;
 SELECT id INTO STRICT book FROM public.books WHERE platform_entity_id=b.platform_entity_id AND environment='SANDBOX' AND currency=currency_code FOR UPDATE;
 amount:=CASE WHEN refund IS NOT NULL THEN r.amount-GREATEST(public.ledger_balance(book,'MERCHANT_AVAILABLE',org,NULL),0) ELSE repayment_amount END;
 SELECT minor_units INTO STRICT digits FROM public.ledger_currencies WHERE currency=currency_code;
 IF amount IS NULL OR amount<=0 OR amount<>round(amount,digits) THEN RAISE EXCEPTION 'Positive exact recovery money required' USING ERRCODE='23514'; END IF;
 IF refund IS NOT NULL AND (r.status NOT IN ('REQUESTED','APPROVED') OR NOT EXISTS(SELECT 1 FROM public.payout_requests WHERE organization_id=org AND environment='SANDBOX' AND currency=currency_code AND posted AND outcome='SUCCEEDED'))
 THEN RAISE EXCEPTION 'Post-payout unreserved refund required' USING ERRCODE='23514'; END IF;
 INSERT INTO public.treasury_recoveries(id,organization_id,environment,platform_entity_id,binding_id,provider_account_id,refund_id,kind,amount,currency,request_reference,requested_by,reason)
 VALUES(target,org,'SANDBOX',b.platform_entity_id,b.id,b.provider_account_id,refund,kind_code,amount,currency_code,reference,public.execution_user(),reason_text);
 PERFORM public.treasury_audit(target,'TREASURY_RECOVERY_REQUESTED',org); RETURN target;
END $$;
