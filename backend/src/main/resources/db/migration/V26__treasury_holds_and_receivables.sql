-- Explicit credit exposure for a post-payout refund. This never increases a PSP asset.
CREATE TABLE treasury_recoveries (
 id uuid PRIMARY KEY, organization_id uuid NOT NULL REFERENCES organizations(id), environment text NOT NULL CHECK(environment='SANDBOX'),
 platform_entity_id uuid NOT NULL REFERENCES platform_entities(id), binding_id uuid NOT NULL, provider_account_id uuid NOT NULL,
 refund_id uuid REFERENCES refunds(id), kind text NOT NULL CHECK(kind IN ('REFUND_ADVANCE','REPAYMENT')),
 amount numeric(19,4) NOT NULL CHECK(amount>0), currency varchar(3) NOT NULL REFERENCES ledger_currencies(currency),
 request_reference varchar(100) NOT NULL, requested_by uuid NOT NULL REFERENCES users(id),
 approved_by uuid REFERENCES users(id), approver_auth_version bigint, journal_id uuid REFERENCES ledger_journals(id),
 state text NOT NULL DEFAULT 'REQUESTED' CHECK(state IN ('REQUESTED','APPROVED','POSTED')), reason varchar(500) NOT NULL,
 created_at timestamptz NOT NULL DEFAULT clock_timestamp(), UNIQUE(organization_id,environment,request_reference),
 UNIQUE(refund_id), CHECK((kind='REFUND_ADVANCE')=(refund_id IS NOT NULL)),
 FOREIGN KEY(organization_id,environment,binding_id,platform_entity_id,provider_account_id)
 REFERENCES merchant_provider_accounts(organization_id,environment,id,platform_entity_id,provider_account_id)
);
-- Preserve all prior journal dimension rules and add only the two approved receivable effects.
DO $$ DECLARE c record; BEGIN
 FOR c IN SELECT conname FROM pg_constraint WHERE conrelid='ledger_journals'::regclass AND contype='c'
 AND pg_get_constraintdef(oid) LIKE '%effect%' AND (pg_get_constraintdef(oid) LIKE '%RESERVE%' OR pg_get_constraintdef(oid) LIKE '%REVERSAL%') LOOP
 EXECUTE format('ALTER TABLE ledger_journals DROP CONSTRAINT %I',c.conname); END LOOP;
END $$;
ALTER TABLE ledger_journals ADD CHECK(effect IN ('CAPTURE','FUNDING','RESERVE','RELEASE','DISBURSE','REVERSAL','RECOVERY','RECOVERY_REPAY'));
ALTER TABLE ledger_journals ADD CHECK(
 (effect IN ('CAPTURE','FUNDING') AND payment_id IS NOT NULL AND approval_id IS NULL AND reservation_id IS NULL AND reverses_journal_id IS NULL)
 OR (effect IN ('RESERVE','RELEASE','DISBURSE') AND approval_id IS NOT NULL AND reservation_id IS NOT NULL AND reverses_journal_id IS NULL)
 OR (effect='REVERSAL' AND approval_id IS NOT NULL AND reverses_journal_id IS NOT NULL AND reservation_id IS NULL)
 OR (effect IN ('RECOVERY','RECOVERY_REPAY') AND approval_id IS NULL AND reservation_id IS NULL AND reverses_journal_id IS NULL AND payment_id IS NULL));

CREATE FUNCTION treasury_hold(org uuid, entity_binding uuid, money_amount numeric, money_currency text, reason_text text) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=NULLIF(current_setting('app.platform_entity_id',true),'')::uuid; target uuid:=gen_random_uuid(); book uuid; digits integer;
BEGIN
 IF current_setting('app.environment',true) IS DISTINCT FROM 'SANDBOX' OR current_setting('app.actor_kind',true) IS DISTINCT FROM 'USER'
 OR NOT(public.platform_allowed(entity,'SANDBOX','platform:ledger:approve') OR public.platform_allowed(entity,'SANDBOX','platform:verification:review'))
 THEN RAISE EXCEPTION 'Finance or risk required' USING ERRCODE='42501'; END IF;
 IF NOT EXISTS(SELECT 1 FROM public.merchant_provider_accounts WHERE id=entity_binding AND organization_id=org AND platform_entity_id=entity AND environment='SANDBOX')
 THEN RAISE EXCEPTION 'Hold source outside scope' USING ERRCODE='42501'; END IF;
 SELECT id INTO STRICT book FROM public.books WHERE platform_entity_id=entity AND environment='SANDBOX' AND currency=money_currency FOR UPDATE;
 SELECT minor_units INTO STRICT digits FROM public.ledger_currencies WHERE currency=money_currency;
 IF money_amount IS NULL OR money_amount<=0 OR money_amount<>round(money_amount,digits) OR reason_text IS NULL OR length(btrim(reason_text)) NOT BETWEEN 3 AND 500
 THEN RAISE EXCEPTION 'Hold amount/reason required' USING ERRCODE='22023'; END IF;
 INSERT INTO public.treasury_holds(id,organization_id,environment,platform_entity_id,currency,amount,reason,created_by)
 VALUES(target,org,'SANDBOX',entity,money_currency,money_amount,reason_text,public.execution_user());
 PERFORM public.treasury_audit(target,'TREASURY_HOLD_PLACED'); RETURN target;
END $$;
CREATE FUNCTION treasury_release_hold(hold uuid, reason_text text) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_finance(); h public.treasury_holds;
BEGIN
 SELECT * INTO h FROM public.treasury_holds WHERE id=hold AND platform_entity_id=entity AND environment='SANDBOX' FOR UPDATE;
 IF NOT FOUND OR h.created_by=public.execution_user() THEN RAISE EXCEPTION 'Independent hold release required' USING ERRCODE='42501'; END IF;
 IF reason_text IS NULL OR length(btrim(reason_text)) NOT BETWEEN 3 AND 500 THEN RAISE EXCEPTION 'Release reason required' USING ERRCODE='22023'; END IF;
 PERFORM 1 FROM public.books WHERE platform_entity_id=entity AND environment='SANDBOX' AND currency=h.currency FOR UPDATE;
 UPDATE public.treasury_holds SET released_at=clock_timestamp() WHERE id=h.id AND released_at IS NULL;
 PERFORM public.treasury_audit(h.id,'TREASURY_HOLD_RELEASED'); RETURN h.id;
END $$;
CREATE FUNCTION treasury_recovery_request(refund uuid, repayment_binding uuid, repayment_amount numeric, reference text, reason_text text) RETURNS uuid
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
 -- Repayment currency is selected from the binding's existing debt, never inferred from input money.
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
CREATE FUNCTION treasury_recovery_approve(recovery uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_finance(); r public.treasury_recoveries;
BEGIN
 SELECT * INTO r FROM public.treasury_recoveries WHERE id=recovery AND platform_entity_id=entity AND environment='SANDBOX' FOR UPDATE;
 IF NOT FOUND OR r.requested_by=public.execution_user() THEN RAISE EXCEPTION 'Independent recovery approver required' USING ERRCODE='42501'; END IF;
 IF r.state<>'REQUESTED' THEN RETURN r.id; END IF;
 UPDATE public.treasury_recoveries SET state='APPROVED',approved_by=public.execution_user(),approver_auth_version=(SELECT auth_version FROM public.users WHERE id=public.execution_user()) WHERE id=r.id;
 PERFORM public.treasury_audit(r.id,'TREASURY_RECOVERY_APPROVED'); RETURN r.id;
END $$;
CREATE FUNCTION treasury_recovery_post(recovery uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_service(); r public.treasury_recoveries; book uuid; target uuid:=gen_random_uuid(); evidence uuid:=gen_random_uuid(); approval uuid; payload jsonb;
BEGIN
 SELECT * INTO r FROM public.treasury_recoveries WHERE id=recovery AND platform_entity_id=entity AND environment='SANDBOX' FOR UPDATE;
 IF NOT FOUND THEN RAISE EXCEPTION 'Recovery outside scope' USING ERRCODE='42501'; END IF;
 IF r.state='POSTED' THEN RETURN r.journal_id; END IF;
 PERFORM public.ledger_service_current('platform:ledger:post');
 SELECT id INTO STRICT book FROM public.books WHERE platform_entity_id=entity AND environment='SANDBOX' AND currency=r.currency FOR UPDATE;
 IF r.state<>'APPROVED' OR NOT EXISTS(SELECT 1 FROM public.users u JOIN public.platform_user_roles pr ON pr.user_id=u.id AND pr.role='PLATFORM_FINANCE'
 WHERE u.id=r.approved_by AND u.status='ACTIVE' AND u.email_verified_at IS NOT NULL AND u.auth_version=r.approver_auth_version)
 THEN RAISE EXCEPTION 'Current recovery approval required' USING ERRCODE='42501'; END IF;
 IF r.kind='REFUND_ADVANCE' THEN
 SELECT approval_id INTO approval FROM public.refund_requests WHERE id=r.refund_id;
 payload:=public.ledger_checked_approval(approval,'platform:ledger:post');
 IF EXISTS(SELECT 1 FROM public.ledger_reservations WHERE id=approval) OR (payload->>'amount')::numeric-public.ledger_balance(book,'MERCHANT_AVAILABLE',r.organization_id,NULL)<>r.amount
 THEN RAISE EXCEPTION 'Recovery must fund the approved refund shortfall exactly' USING ERRCODE='23514'; END IF;
 ELSE
 IF public.ledger_balance(book,'MERCHANT_RECEIVABLE',r.organization_id,NULL)<r.amount OR public.ledger_balance(book,'MERCHANT_AVAILABLE',r.organization_id,NULL)<r.amount
 THEN RAISE EXCEPTION 'Repayment exceeds own available funds or debt' USING ERRCODE='23514'; END IF;
 END IF;
 INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
 VALUES(evidence,'ORGANIZATION',r.organization_id,r.organization_id,'SANDBOX','TREASURY_RECOVERY_CONFIRMED',1,'TREASURY_RECOVERY',r.id,1,'SERVICE',NULLIF(current_setting('app.actor_id',true),'')::uuid,current_setting('app.correlation_id',true),jsonb_build_object('recoveryId',r.id,'kind',r.kind,'refundId',r.refund_id));
 INSERT INTO public.ledger_journals(id,platform_entity_id,environment,currency,book_id,organization_id,merchant_provider_account_id,provider_account_id,effect,business_reference,fingerprint,evidence_event_id,gross,provider_fee,platform_fee,actor_id,service_grant_id,grant_version,correlation_id)
 VALUES(target,entity,'SANDBOX',r.currency,book,r.organization_id,r.binding_id,r.provider_account_id,CASE r.kind WHEN 'REFUND_ADVANCE' THEN 'RECOVERY' ELSE 'RECOVERY_REPAY' END,
 'recovery:'||r.id,encode(sha256(convert_to(to_jsonb(r)::text,'UTF8')),'hex'),evidence,r.amount,0,0,NULLIF(current_setting('app.actor_id',true),'')::uuid,NULLIF(current_setting('app.service_grant_id',true),'')::uuid,NULLIF(current_setting('app.authorization_version',true),'')::bigint,current_setting('app.correlation_id',true));
 PERFORM public.ledger_append_line(target,1,CASE r.kind WHEN 'REFUND_ADVANCE' THEN 'MERCHANT_RECEIVABLE' ELSE 'MERCHANT_AVAILABLE' END,'DEBIT',r.amount);
 PERFORM public.ledger_append_line(target,2,CASE r.kind WHEN 'REFUND_ADVANCE' THEN 'MERCHANT_AVAILABLE' ELSE 'MERCHANT_RECEIVABLE' END,'CREDIT',r.amount);
 IF r.kind='REFUND_ADVANCE' THEN PERFORM public.ledger_reserve(approval); END IF;
 UPDATE public.treasury_recoveries SET state='POSTED',journal_id=target WHERE id=r.id;
 PERFORM public.ledger_contract_audit(target,evidence); RETURN target;
END $$;
ALTER TABLE treasury_recoveries ENABLE ROW LEVEL SECURITY;
ALTER TABLE treasury_recoveries FORCE ROW LEVEL SECURITY;
CREATE POLICY recovery_read ON treasury_recoveries FOR SELECT USING(tenant_allowed(organization_id,environment,'org:payout:read') OR platform_allowed(platform_entity_id,environment,'platform:treasury:read'));
REVOKE ALL ON treasury_recoveries FROM PUBLIC,app_user,app_worker;
GRANT SELECT ON treasury_recoveries TO app_user;
REVOKE ALL ON FUNCTION treasury_hold(uuid,uuid,numeric,text,text),treasury_release_hold(uuid,text),treasury_recovery_request(uuid,uuid,numeric,text,text),treasury_recovery_approve(uuid),treasury_recovery_post(uuid) FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION treasury_hold(uuid,uuid,numeric,text,text),treasury_release_hold(uuid,text),treasury_recovery_request(uuid,uuid,numeric,text,text),treasury_recovery_approve(uuid),treasury_recovery_post(uuid) TO app_user;
