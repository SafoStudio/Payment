CREATE OR REPLACE FUNCTION platform_allowed(entity uuid, env text, permission text) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT current_setting('app.scope',true)='PLATFORM'
    AND entity=NULLIF(current_setting('app.platform_entity_id',true),'')::uuid
    AND env=current_setting('app.environment',true) AND public.execution_permissions() ? permission
    AND ((public.execution_identity_valid() AND EXISTS (
      SELECT 1 FROM public.platform_user_roles r WHERE r.user_id=public.execution_user() AND (
        (r.role='PLATFORM_ADMIN' AND permission IN ('platform:catalog:manage','platform:provider_account:read','platform:provider_account:manage','platform:provider_secret:manage')) OR
        (r.role='PLATFORM_RISK' AND permission IN ('platform:verification:review','platform:risk:read','platform:provider_account:read')) OR
        (r.role='PLATFORM_FINANCE' AND permission IN ('platform:treasury:read','platform:reconciliation:read','platform:provider_account:read','platform:ledger:approve','platform:ledger:repair:request')))))
      OR (current_setting('app.actor_kind',true)='SERVICE' AND EXISTS (
        SELECT 1 FROM public.service_grants g WHERE g.id=NULLIF(current_setting('app.service_grant_id',true),'')::uuid
          AND g.scope_kind='PLATFORM' AND g.platform_entity_id=entity AND g.environment=env
          AND g.service_id=NULLIF(current_setting('app.actor_id',true),'')::uuid
          AND g.version=NULLIF(current_setting('app.authorization_version',true),'')::bigint
          AND g.revoked_at IS NULL AND g.expires_at>statement_timestamp() AND permission=ANY(g.permissions))))
$$;

CREATE TABLE ledger_approvals (
  id uuid PRIMARY KEY, platform_entity_id uuid NOT NULL, environment varchar(8) NOT NULL,
  organization_id uuid NOT NULL REFERENCES organizations(id), operation varchar(16) NOT NULL CHECK(operation IN ('PAYOUT','REFUND','REVERSE')),
  request_reference varchar(100) NOT NULL, evidence_event_id uuid NOT NULL UNIQUE REFERENCES outbox_events(id),
  payload jsonb NOT NULL, payload_hash varchar(64) NOT NULL CHECK(payload_hash ~ '^[0-9a-f]{64}$'),
  initiated_by uuid NOT NULL REFERENCES users(id), expires_at timestamptz NOT NULL,
  state varchar(16) NOT NULL DEFAULT 'PENDING' CHECK(state IN ('PENDING','APPROVED')),
  approved_by uuid REFERENCES users(id), approver_auth_version bigint, approved_at timestamptz,
  CHECK((state='PENDING' AND approved_by IS NULL AND approver_auth_version IS NULL AND approved_at IS NULL)
    OR (state='APPROVED' AND approved_by IS NOT NULL AND approved_by<>initiated_by AND approver_auth_version IS NOT NULL AND approved_at IS NOT NULL)),
  UNIQUE(platform_entity_id,environment,organization_id,operation,request_reference)
);
CREATE TABLE ledger_reservations (
  id uuid PRIMARY KEY REFERENCES ledger_approvals(id), platform_entity_id uuid NOT NULL,
  environment varchar(8) NOT NULL, currency varchar(3) NOT NULL, book_id uuid NOT NULL,
  organization_id uuid NOT NULL REFERENCES organizations(id), merchant_provider_account_id uuid NOT NULL,
  provider_account_id uuid NOT NULL, payment_id uuid,
  kind varchar(8) NOT NULL CHECK(kind IN ('PAYOUT','REFUND')), amount numeric(19,4) NOT NULL CHECK(amount>0 AND amount<=999999999999999.9999),
  CHECK((kind='REFUND')=(payment_id IS NOT NULL)),
  state varchar(16) NOT NULL DEFAULT 'OPEN' CHECK(state IN ('OPEN','UNKNOWN','RELEASED','CONSUMED')),
  reserve_journal_id uuid NOT NULL REFERENCES ledger_journals(id) DEFERRABLE INITIALLY DEFERRED,
  final_journal_id uuid REFERENCES ledger_journals(id),
  CHECK((state IN ('OPEN','UNKNOWN') AND final_journal_id IS NULL) OR (state IN ('RELEASED','CONSUMED') AND final_journal_id IS NOT NULL)),
  FOREIGN KEY(platform_entity_id,environment,currency,book_id) REFERENCES books(platform_entity_id,environment,currency,id),
  FOREIGN KEY(organization_id,environment,merchant_provider_account_id,platform_entity_id,provider_account_id)
    REFERENCES merchant_provider_accounts(organization_id,environment,id,platform_entity_id,provider_account_id),
  FOREIGN KEY(organization_id,environment,payment_id,merchant_provider_account_id,platform_entity_id,provider_account_id,currency)
    REFERENCES payments(organization_id,environment,id,merchant_provider_account_id,platform_entity_id,provider_account_id,currency)
);
CREATE INDEX ix_ledger_source_held ON ledger_reservations(book_id,provider_account_id) WHERE state IN ('OPEN','UNKNOWN');
ALTER TABLE ledger_journals DROP CONSTRAINT ledger_journals_effect_check;
ALTER TABLE ledger_journals ADD CHECK(effect IN ('CAPTURE','FUNDING','RESERVE','RELEASE','DISBURSE','REVERSAL'));
ALTER TABLE ledger_journals DROP CONSTRAINT ledger_journals_payment_id_effect_key;
CREATE UNIQUE INDEX ix_payment_ledger_effect ON ledger_journals(payment_id,effect) WHERE effect IN ('CAPTURE','FUNDING');
ALTER TABLE ledger_journals ALTER COLUMN payment_id DROP NOT NULL;
ALTER TABLE ledger_journals ADD COLUMN approval_id uuid REFERENCES ledger_approvals(id);
ALTER TABLE ledger_journals ADD COLUMN reservation_id uuid REFERENCES ledger_reservations(id) DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE ledger_journals ADD COLUMN reverses_journal_id uuid UNIQUE REFERENCES ledger_journals(id);
ALTER TABLE ledger_journals ADD CHECK(
  (effect IN ('CAPTURE','FUNDING') AND payment_id IS NOT NULL AND approval_id IS NULL AND reservation_id IS NULL AND reverses_journal_id IS NULL)
  OR (effect IN ('RESERVE','RELEASE','DISBURSE') AND approval_id IS NOT NULL AND reservation_id IS NOT NULL AND reverses_journal_id IS NULL)
  OR (effect='REVERSAL' AND approval_id IS NOT NULL AND reverses_journal_id IS NOT NULL AND reservation_id IS NULL));
ALTER TABLE ledger_journals ADD FOREIGN KEY(organization_id,environment,merchant_provider_account_id,platform_entity_id,provider_account_id)
  REFERENCES merchant_provider_accounts(organization_id,environment,id,platform_entity_id,provider_account_id);

CREATE FUNCTION ledger_approval_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP='DELETE' OR (NEW.id,NEW.platform_entity_id,NEW.environment,NEW.organization_id,NEW.operation,NEW.request_reference,
    NEW.evidence_event_id,NEW.payload,NEW.payload_hash,NEW.initiated_by,NEW.expires_at)
    IS DISTINCT FROM (OLD.id,OLD.platform_entity_id,OLD.environment,OLD.organization_id,OLD.operation,OLD.request_reference,
    OLD.evidence_event_id,OLD.payload,OLD.payload_hash,OLD.initiated_by,OLD.expires_at)
    OR OLD.state<>'PENDING' OR NEW.state<>'APPROVED'
    THEN RAISE EXCEPTION 'Immutable approval payload/transition' USING ERRCODE='23514'; END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER approval_immutable BEFORE UPDATE OR DELETE ON ledger_approvals FOR EACH ROW EXECUTE FUNCTION ledger_approval_immutable();
CREATE FUNCTION ledger_reservation_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP='DELETE' OR (NEW.id,NEW.platform_entity_id,NEW.environment,NEW.currency,NEW.book_id,NEW.organization_id,
    NEW.merchant_provider_account_id,NEW.provider_account_id,NEW.payment_id,NEW.kind,NEW.amount,NEW.reserve_journal_id)
    IS DISTINCT FROM (OLD.id,OLD.platform_entity_id,OLD.environment,OLD.currency,OLD.book_id,OLD.organization_id,
    OLD.merchant_provider_account_id,OLD.provider_account_id,OLD.payment_id,OLD.kind,OLD.amount,OLD.reserve_journal_id)
    OR OLD.state NOT IN ('OPEN','UNKNOWN') OR NEW.state NOT IN ('UNKNOWN','RELEASED','CONSUMED')
    THEN RAISE EXCEPTION 'Immutable reservation/transition' USING ERRCODE='23514'; END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER reservation_immutable BEFORE UPDATE OR DELETE ON ledger_reservations FOR EACH ROW EXECUTE FUNCTION ledger_reservation_immutable();

CREATE FUNCTION ledger_service_current(permission text) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE g public.service_grants; entity uuid:=NULLIF(current_setting('app.platform_entity_id',true),'')::uuid;
  env text:=current_setting('app.environment',true);
BEGIN
  SELECT * INTO g FROM public.service_grants WHERE id=NULLIF(current_setting('app.service_grant_id',true),'')::uuid FOR SHARE;
  IF NOT FOUND OR g.expires_at<=clock_timestamp() OR current_setting('app.actor_kind',true) IS DISTINCT FROM 'SERVICE'
    OR public.platform_allowed(entity,env,permission) IS NOT TRUE
    THEN RAISE EXCEPTION 'Current ledger service grant required' USING ERRCODE='42501'; END IF;
END $$;

CREATE FUNCTION ledger_request_payload(evidence uuid) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE e public.outbox_events; binding public.merchant_provider_accounts; payment public.payments;
  original public.ledger_journals; u public.users; membership public.organization_memberships;
  entity uuid:=NULLIF(current_setting('app.platform_entity_id',true),'')::uuid; env text:=current_setting('app.environment',true);
  op text; ref text; reason text; request_currency text; amount numeric; book uuid; org uuid; digits integer;
BEGIN
  IF current_setting('app.actor_kind',true) IS DISTINCT FROM 'SERVICE'
    OR NOT(COALESCE(public.platform_allowed(entity,env,'platform:ledger:post'),false)
      OR COALESCE(public.platform_allowed(entity,env,'platform:ledger:repair'),false))
    THEN RAISE EXCEPTION 'Ledger request service required' USING ERRCODE='42501'; END IF;
  SELECT * INTO e FROM public.outbox_events WHERE id=evidence FOR SHARE;
  IF NOT FOUND OR e.environment<>env OR e.actor_kind<>'USER' OR e.schema_version<>1
    THEN RAISE EXCEPTION 'Invalid ledger request evidence' USING ERRCODE='23514'; END IF;
  ref:=e.payload->>'requestReference'; reason:=e.payload->>'reason';
  IF ref IS NULL OR length(ref) NOT BETWEEN 1 AND 100 OR reason IS NULL OR length(btrim(reason)) NOT BETWEEN 1 AND 500
    THEN RAISE EXCEPTION 'Reference and reason required' USING ERRCODE='23514'; END IF;
  SELECT * INTO u FROM public.users WHERE id=e.actor_id FOR SHARE;
  IF NOT FOUND OR u.status<>'ACTIVE' OR u.email_verified_at IS NULL
    OR (e.payload->>'authenticationVersion')::bigint IS DISTINCT FROM u.auth_version
    THEN RAISE EXCEPTION 'Request identity revoked' USING ERRCODE='42501'; END IF;
  IF e.event_type='LEDGER_REPAIR_REQUESTED' AND e.scope_kind='PLATFORM' AND e.scope_id=entity AND e.aggregate_type='JOURNAL' THEN
    PERFORM public.ledger_service_current('platform:ledger:repair');
    IF NOT EXISTS(SELECT 1 FROM public.platform_user_roles WHERE user_id=u.id AND role='PLATFORM_FINANCE')
      THEN RAISE EXCEPTION 'Finance repair initiator required' USING ERRCODE='42501'; END IF;
    SELECT * INTO original FROM public.ledger_journals WHERE id=e.aggregate_id AND platform_entity_id=entity AND environment=env;
    IF NOT FOUND OR original.effect NOT IN ('CAPTURE','FUNDING')
      THEN RAISE EXCEPTION 'Only original capture/funding can be repaired' USING ERRCODE='23514'; END IF;
    op:='REVERSE'; org:=original.organization_id; request_currency:=original.currency; amount:=original.gross; book:=original.book_id;
    SELECT * INTO STRICT binding FROM public.merchant_provider_accounts WHERE id=original.merchant_provider_account_id;
    SELECT * INTO STRICT payment FROM public.payments WHERE id=original.payment_id;
  ELSIF e.event_type='LEDGER_RESERVATION_REQUESTED' AND e.scope_kind='ORGANIZATION' THEN
    PERFORM public.ledger_service_current('platform:ledger:post');
    op:=e.payload->>'kind'; org:=e.organization_id; request_currency:=e.payload->>'currency';
    IF op NOT IN ('PAYOUT','REFUND') OR op IS NULL OR (e.payload->>'amount') IS NULL
      OR (e.payload->>'amount') !~ '^[0-9]{1,15}(\.[0-9]{1,4})?$'
      THEN RAISE EXCEPTION 'Invalid reservation money/kind' USING ERRCODE='23514'; END IF;
    amount:=(e.payload->>'amount')::numeric;
    IF op='REFUND' AND e.aggregate_type='PAYMENT' THEN
      SELECT * INTO payment FROM public.payments WHERE id=e.aggregate_id AND organization_id=org AND environment=env AND platform_entity_id=entity;
      IF NOT FOUND OR payment.currency<>request_currency THEN RAISE EXCEPTION 'Original refund source required' USING ERRCODE='23514'; END IF;
      SELECT * INTO STRICT binding FROM public.merchant_provider_accounts WHERE id=payment.merchant_provider_account_id;
    ELSIF op='PAYOUT' AND e.aggregate_type='MERCHANT_PROVIDER_ACCOUNT' THEN
      SELECT * INTO binding FROM public.merchant_provider_accounts WHERE id=e.aggregate_id AND organization_id=org AND environment=env AND platform_entity_id=entity;
      IF NOT FOUND THEN RAISE EXCEPTION 'Own payout binding required' USING ERRCODE='42501'; END IF;
    ELSE RAISE EXCEPTION 'Invalid reservation aggregate' USING ERRCODE='23514'; END IF;
    SELECT * INTO membership FROM public.organization_memberships WHERE organization_id=org AND user_id=u.id FOR SHARE;
    IF NOT FOUND OR membership.status<>'ACTIVE' OR (e.payload->>'membershipVersion')::bigint IS DISTINCT FROM membership.version
      OR NOT(membership.role IN ('OWNER','ADMIN','FINANCE') OR env='SANDBOX' AND membership.role='DEVELOPER')
      OR NOT EXISTS(SELECT 1 FROM public.organizations WHERE id=org AND status='ACTIVE')
      THEN RAISE EXCEPTION 'Current request membership required' USING ERRCODE='42501'; END IF;
    SELECT id INTO book FROM public.books WHERE platform_entity_id=entity AND environment=env AND books.currency=request_currency;
    SELECT minor_units INTO digits FROM public.ledger_currencies WHERE ledger_currencies.currency=request_currency;
    IF book IS NULL OR digits IS NULL OR amount<=0 OR amount>999999999999999.9999 OR amount<>round(amount,digits)
      THEN RAISE EXCEPTION 'Unsupported reservation precision/book' USING ERRCODE='23514'; END IF;
    amount:=round(amount,digits);
  ELSE RAISE EXCEPTION 'Unsupported ledger request' USING ERRCODE='23514'; END IF;
  RETURN jsonb_build_object('operation',op,'requestReference',ref,'reason',reason,'organizationId',org,
    'platformEntityId',entity,'environment',env,'bookId',book,'currency',request_currency,'amount',amount::text,
    'bindingId',binding.id,'providerAccountId',binding.provider_account_id,'paymentId',payment.id,
    'originalJournalId',original.id,'initiatedBy',u.id,'authenticationVersion',u.auth_version,
    'membershipVersion',membership.version,'refundFeePolicy','NO_ADDITIONAL_FEE','originalFeeRefundPolicy','RETAIN_ORIGINAL');
END $$;

CREATE FUNCTION ledger_prepare_approval(evidence uuid,expires_in integer DEFAULT 900) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE request_payload jsonb; hash text; existing public.ledger_approvals; target uuid;
BEGIN
  IF expires_in IS NULL OR expires_in<1 OR expires_in>900 THEN RAISE EXCEPTION 'Invalid approval lifetime' USING ERRCODE='23514'; END IF;
  request_payload:=public.ledger_request_payload(evidence); hash:=encode(sha256(convert_to(request_payload::text,'UTF8')),'hex');
  -- Serialize proposals by book, so concurrent duplicate references never select another payload.
  PERFORM 1 FROM public.books WHERE id=(request_payload->>'bookId')::uuid FOR UPDATE;
  SELECT * INTO existing FROM public.ledger_approvals WHERE platform_entity_id=(request_payload->>'platformEntityId')::uuid
    AND environment=request_payload->>'environment' AND organization_id=(request_payload->>'organizationId')::uuid
    AND operation=request_payload->>'operation' AND request_reference=request_payload->>'requestReference';
  IF FOUND THEN
    IF existing.payload_hash<>hash THEN RAISE EXCEPTION 'Conflicting approval reference' USING ERRCODE='23505'; END IF;
    RETURN existing.id;
  END IF;
  target:=gen_random_uuid();
  INSERT INTO public.ledger_approvals(id,platform_entity_id,environment,organization_id,operation,request_reference,
    evidence_event_id,payload,payload_hash,initiated_by,expires_at)
  VALUES(target,(request_payload->>'platformEntityId')::uuid,request_payload->>'environment',(request_payload->>'organizationId')::uuid,
    request_payload->>'operation',request_payload->>'requestReference',evidence,request_payload,hash,(request_payload->>'initiatedBy')::uuid,clock_timestamp()+make_interval(secs=>expires_in));
  RETURN target;
END $$;

CREATE FUNCTION ledger_approve(approval uuid, expected_hash text) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE a public.ledger_approvals; u public.users; authenticated timestamptz;
BEGIN
  SELECT * INTO a FROM public.ledger_approvals WHERE id=approval FOR UPDATE;
  IF NOT FOUND OR current_setting('app.actor_kind',true) IS DISTINCT FROM 'USER'
    OR public.platform_allowed(a.platform_entity_id,a.environment,'platform:ledger:approve') IS NOT TRUE
    OR expected_hash IS DISTINCT FROM a.payload_hash OR a.initiated_by=public.execution_user()
    THEN RAISE EXCEPTION 'Independent scoped approval required' USING ERRCODE='42501'; END IF;
  SELECT * INTO STRICT u FROM public.users WHERE id=public.execution_user() FOR SHARE;
  authenticated:=NULLIF(current_setting('app.authenticated_at',true),'')::timestamptz;
  IF u.email_verified_at IS NULL OR a.expires_at<=clock_timestamp()
    OR (a.environment='LIVE' AND (authenticated IS NULL OR authenticated<clock_timestamp()-interval '15 minutes'))
    THEN RAISE EXCEPTION 'Approval expired or recent authentication required' USING ERRCODE='42501'; END IF;
  IF a.state='APPROVED' THEN RETURN a.id; END IF;
  UPDATE public.ledger_approvals SET state='APPROVED',approved_by=u.id,approver_auth_version=u.auth_version,approved_at=clock_timestamp() WHERE id=a.id;
  RETURN a.id;
END $$;

CREATE FUNCTION ledger_checked_approval(approval uuid, permission text) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE a public.ledger_approvals; payload jsonb; approver public.users;
BEGIN
  PERFORM public.ledger_service_current(permission);
  SELECT * INTO a FROM public.ledger_approvals WHERE id=approval;
  IF NOT FOUND OR a.platform_entity_id IS DISTINCT FROM NULLIF(current_setting('app.platform_entity_id',true),'')::uuid
    OR a.environment IS DISTINCT FROM current_setting('app.environment',true)
    THEN RAISE EXCEPTION 'Approval outside scope' USING ERRCODE='42501'; END IF;
  PERFORM 1 FROM public.books WHERE id=(a.payload->>'bookId')::uuid FOR UPDATE;
  SELECT * INTO STRICT a FROM public.ledger_approvals WHERE id=approval FOR SHARE;
  PERFORM public.ledger_service_current(permission);
  payload:=public.ledger_request_payload(a.evidence_event_id);
  SELECT * INTO approver FROM public.users WHERE id=a.approved_by FOR SHARE;
  IF a.state<>'APPROVED' OR a.expires_at<=clock_timestamp() OR a.payload IS DISTINCT FROM payload
    OR a.payload_hash<>encode(sha256(convert_to(payload::text,'UTF8')),'hex')
    OR approver.id IS NULL OR approver.status<>'ACTIVE' OR approver.email_verified_at IS NULL
    OR approver.auth_version IS DISTINCT FROM a.approver_auth_version
    OR NOT EXISTS(SELECT 1 FROM public.platform_user_roles WHERE user_id=a.approved_by AND role='PLATFORM_FINANCE')
    THEN RAISE EXCEPTION 'Approval no longer matches current actors/payload' USING ERRCODE='42501'; END IF;
  RETURN payload;
END $$;

CREATE FUNCTION ledger_balance(book uuid,kind text,org uuid,provider uuid) RETURNS numeric
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT COALESCE(sum(CASE WHEN (kind IN ('MERCHANT_PENDING','MERCHANT_AVAILABLE','MERCHANT_RISK_RESERVED',
    'MERCHANT_REFUND_RESERVED','MERCHANT_PAYOUT_RESERVED','FEE_INCOME'))=(e.side='CREDIT') THEN e.amount ELSE -e.amount END),0)
  FROM public.ledger_accounts a JOIN public.ledger_entries e ON e.account_id=a.id
  WHERE a.book_id=book AND a.account_kind=kind AND a.organization_id IS NOT DISTINCT FROM org
    AND a.provider_account_id IS NOT DISTINCT FROM provider
$$;
CREATE FUNCTION ledger_contract_journal(request jsonb,effect_code text,evidence uuid,approval uuid,reservation uuid,original uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE target uuid:=gen_random_uuid(); ref text;
BEGIN
  ref:=CASE WHEN original IS NULL THEN 'reservation:'||reservation::text||':'||lower(effect_code) ELSE 'reversal:'||original::text END;
  INSERT INTO public.ledger_journals(id,platform_entity_id,environment,currency,book_id,organization_id,payment_id,
    merchant_provider_account_id,provider_account_id,effect,business_reference,fingerprint,evidence_event_id,gross,
    provider_fee,platform_fee,actor_id,service_grant_id,grant_version,correlation_id,approval_id,reservation_id,reverses_journal_id)
  VALUES(target,(request->>'platformEntityId')::uuid,request->>'environment',request->>'currency',(request->>'bookId')::uuid,
    (request->>'organizationId')::uuid,(request->>'paymentId')::uuid,(request->>'bindingId')::uuid,(request->>'providerAccountId')::uuid,
    effect_code,ref,encode(sha256(convert_to(request::text||'|'||effect_code,'UTF8')),'hex'),evidence,(request->>'amount')::numeric,
    0,0,NULLIF(current_setting('app.actor_id',true),'')::uuid,NULLIF(current_setting('app.service_grant_id',true),'')::uuid,
    NULLIF(current_setting('app.authorization_version',true),'')::bigint,current_setting('app.correlation_id',true),approval,reservation,original);
  RETURN target;
END $$;
CREATE FUNCTION ledger_contract_audit(journal uuid,evidence uuid) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE j public.ledger_journals;
BEGIN
  SELECT * INTO STRICT j FROM public.ledger_journals WHERE id=journal;
  INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id,causation_id)
    VALUES(gen_random_uuid(),'PLATFORM',j.platform_entity_id,j.platform_entity_id,j.environment,j.id,'LEDGER_'||j.effect,'SUCCESS','SERVICE',j.actor_id,j.correlation_id,evidence::text);
  INSERT INTO public.outbox_events(id,scope_kind,scope_id,platform_entity_id,environment,event_type,schema_version,
    aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,causation_id,payload)
    VALUES(gen_random_uuid(),'PLATFORM',j.platform_entity_id,j.platform_entity_id,j.environment,'JOURNAL_POSTED',1,
      'JOURNAL',j.id,1,'SERVICE',j.actor_id,j.correlation_id,evidence::text,
      jsonb_build_object('journalId',j.id,'organizationId',j.organization_id,'effect',j.effect,'approvalId',j.approval_id));
END $$;

CREATE FUNCTION ledger_reserve(approval uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE request jsonb; a public.ledger_approvals; existing public.ledger_reservations; journal uuid;
  book uuid; org uuid; provider uuid; payment uuid; amount numeric; held numeric; capacity numeric; reserved_kind text;
BEGIN
  request:=public.ledger_checked_approval(approval,'platform:ledger:post');
  IF request->>'operation' NOT IN ('PAYOUT','REFUND') THEN RAISE EXCEPTION 'Reservation approval required' USING ERRCODE='23514'; END IF;
  SELECT * INTO STRICT a FROM public.ledger_approvals WHERE id=approval;
  SELECT * INTO existing FROM public.ledger_reservations WHERE id=approval;
  IF FOUND THEN RETURN existing.id; END IF;
  book:=(request->>'bookId')::uuid; org:=(request->>'organizationId')::uuid;
  provider:=(request->>'providerAccountId')::uuid; payment:=(request->>'paymentId')::uuid; amount:=(request->>'amount')::numeric;
  SELECT COALESCE(sum(r.amount),0) INTO held FROM public.ledger_reservations r
    WHERE r.book_id=book AND r.provider_account_id=provider AND r.state IN ('OPEN','UNKNOWN');
  IF public.ledger_balance(book,'MERCHANT_AVAILABLE',org,NULL)<amount
    OR public.ledger_balance(book,'PSP_AVAILABLE',NULL,provider)-held<amount
    THEN RAISE EXCEPTION 'Insufficient merchant or PSP source funding' USING ERRCODE='23514'; END IF;
  IF request->>'operation'='REFUND' THEN
    SELECT p.amount INTO capacity FROM public.payments p WHERE p.id=payment;
    SELECT COALESCE(sum(r.amount),0) INTO held FROM public.ledger_reservations r
      WHERE r.payment_id=payment AND r.kind='REFUND' AND r.state IN ('OPEN','UNKNOWN','CONSUMED');
    IF held+amount>capacity THEN RAISE EXCEPTION 'Refund exceeds original gross' USING ERRCODE='23514'; END IF;
  END IF;
  journal:=public.ledger_contract_journal(request,'RESERVE',a.evidence_event_id,a.id,a.id,NULL);
  INSERT INTO public.ledger_reservations(id,platform_entity_id,environment,currency,book_id,organization_id,
    merchant_provider_account_id,provider_account_id,payment_id,kind,amount,reserve_journal_id)
  VALUES(a.id,a.platform_entity_id,a.environment,request->>'currency',book,org,(request->>'bindingId')::uuid,provider,payment,request->>'operation',amount,journal);
  reserved_kind:=CASE request->>'operation' WHEN 'PAYOUT' THEN 'MERCHANT_PAYOUT_RESERVED' ELSE 'MERCHANT_REFUND_RESERVED' END;
  PERFORM public.ledger_append_line(journal,1,'MERCHANT_AVAILABLE','DEBIT',amount);
  PERFORM public.ledger_append_line(journal,2,reserved_kind,'CREDIT',amount);
  PERFORM public.ledger_contract_audit(journal,a.evidence_event_id);
  RETURN a.id;
END $$;

CREATE FUNCTION ledger_settle_reservation(evidence uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE e public.outbox_events; r public.ledger_reservations; a public.ledger_approvals;
  target_state text; journal uuid; reserved_kind text;
BEGIN
  PERFORM public.ledger_service_current('platform:ledger:post');
  SELECT * INTO e FROM public.outbox_events WHERE id=evidence;
  IF NOT FOUND OR e.scope_kind<>'ORGANIZATION' OR e.aggregate_type<>'LEDGER_RESERVATION' OR e.schema_version<>1
    OR e.event_type NOT IN ('RESERVATION_UNKNOWN','RESERVATION_FAILED','RESERVATION_SUCCEEDED')
    THEN RAISE EXCEPTION 'Invalid reservation result evidence' USING ERRCODE='23514'; END IF;
  SELECT * INTO r FROM public.ledger_reservations WHERE id=e.aggregate_id
    AND platform_entity_id=NULLIF(current_setting('app.platform_entity_id',true),'')::uuid
    AND environment=current_setting('app.environment',true) AND organization_id=e.organization_id AND environment=e.environment;
  IF NOT FOUND THEN RAISE EXCEPTION 'Reservation outside scope' USING ERRCODE='42501'; END IF;
  PERFORM 1 FROM public.books WHERE id=r.book_id FOR UPDATE;
  SELECT * INTO STRICT r FROM public.ledger_reservations WHERE id=r.id FOR UPDATE;
  PERFORM public.ledger_service_current('platform:ledger:post');
  IF e.event_type='RESERVATION_UNKNOWN' THEN
    IF r.state='OPEN' THEN
      UPDATE public.ledger_reservations SET state='UNKNOWN' WHERE id=r.id;
      INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id,causation_id)
      VALUES(gen_random_uuid(),'PLATFORM',r.platform_entity_id,r.platform_entity_id,r.environment,r.id,'RESERVATION_UNKNOWN','SUCCESS','SERVICE',
        NULLIF(current_setting('app.actor_id',true),'')::uuid,current_setting('app.correlation_id',true),e.id::text);
    END IF;
    RETURN r.id;
  END IF;
  target_state:=CASE e.event_type WHEN 'RESERVATION_FAILED' THEN 'RELEASED' ELSE 'CONSUMED' END;
  IF r.state IN ('RELEASED','CONSUMED') THEN
    IF r.state<>target_state THEN RAISE EXCEPTION 'Conflicting final reservation outcome' USING ERRCODE='23505'; END IF;
    RETURN r.id;
  END IF;
  SELECT * INTO STRICT a FROM public.ledger_approvals WHERE id=r.id;
  reserved_kind:=CASE r.kind WHEN 'PAYOUT' THEN 'MERCHANT_PAYOUT_RESERVED' ELSE 'MERCHANT_REFUND_RESERVED' END;
  IF public.ledger_balance(r.book_id,reserved_kind,r.organization_id,NULL)<r.amount
    OR (target_state='CONSUMED' AND public.ledger_balance(r.book_id,'PSP_AVAILABLE',NULL,r.provider_account_id)<r.amount)
    THEN RAISE EXCEPTION 'Reservation funding invariant violated' USING ERRCODE='23514'; END IF;
  journal:=public.ledger_contract_journal(a.payload,CASE target_state WHEN 'RELEASED' THEN 'RELEASE' ELSE 'DISBURSE' END,e.id,a.id,r.id,NULL);
  PERFORM public.ledger_append_line(journal,1,reserved_kind,'DEBIT',r.amount);
  PERFORM public.ledger_append_line(journal,2,CASE target_state WHEN 'RELEASED' THEN 'MERCHANT_AVAILABLE' ELSE 'PSP_AVAILABLE' END,'CREDIT',r.amount);
  UPDATE public.ledger_reservations SET state=target_state,final_journal_id=journal WHERE id=r.id;
  PERFORM public.ledger_contract_audit(journal,e.id);
  RETURN r.id;
END $$;

CREATE FUNCTION ledger_reverse(approval uuid) RETURNS uuid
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

CREATE FUNCTION ledger_reservation_consistent() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE j public.ledger_journals; r public.ledger_reservations;
BEGIN
  IF TG_TABLE_NAME='ledger_reservations' THEN SELECT * INTO STRICT j FROM public.ledger_journals WHERE id=NEW.reserve_journal_id;
  ELSE j:=NEW; END IF;
  IF j.effect NOT IN ('RESERVE','RELEASE','DISBURSE') THEN RETURN NULL; END IF;
  SELECT * INTO r FROM public.ledger_reservations WHERE id=j.reservation_id;
  IF NOT FOUND OR (r.platform_entity_id,r.environment,r.currency,r.book_id,r.organization_id,r.provider_account_id,r.amount,r.id)
    IS DISTINCT FROM (j.platform_entity_id,j.environment,j.currency,j.book_id,j.organization_id,j.provider_account_id,j.gross,j.approval_id)
    OR (j.effect='RESERVE' AND r.reserve_journal_id<>j.id)
    OR (j.effect='RELEASE' AND (r.final_journal_id<>j.id OR r.state<>'RELEASED'))
    OR (j.effect='DISBURSE' AND (r.final_journal_id<>j.id OR r.state<>'CONSUMED'))
    THEN RAISE EXCEPTION 'Reservation journal mismatch' USING ERRCODE='23514'; END IF;
  RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER reservation_journal_required AFTER INSERT ON ledger_reservations
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger_reservation_consistent();
CREATE CONSTRAINT TRIGGER journal_reservation_required AFTER INSERT ON ledger_journals
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger_reservation_consistent();

ALTER TABLE ledger_approvals ENABLE ROW LEVEL SECURITY;
ALTER TABLE ledger_approvals FORCE ROW LEVEL SECURITY;
ALTER TABLE ledger_reservations ENABLE ROW LEVEL SECURITY;
ALTER TABLE ledger_reservations FORCE ROW LEVEL SECURITY;
CREATE POLICY ledger_approval_read ON ledger_approvals FOR SELECT USING (
  platform_allowed(platform_entity_id,environment,'platform:ledger:approve') OR platform_allowed(platform_entity_id,environment,'platform:ledger:post')
  OR platform_allowed(platform_entity_id,environment,'platform:ledger:repair'));
CREATE POLICY ledger_reservation_read ON ledger_reservations FOR SELECT USING (
  platform_allowed(platform_entity_id,environment,'platform:treasury:read') OR platform_allowed(platform_entity_id,environment,'platform:ledger:post'));
REVOKE ALL ON ledger_approvals,ledger_reservations FROM PUBLIC,app_user,app_worker;
GRANT SELECT ON ledger_approvals,ledger_reservations TO app_user;
REVOKE ALL ON FUNCTION ledger_approval_immutable(),ledger_reservation_immutable(),ledger_service_current(text),ledger_request_payload(uuid),
  ledger_prepare_approval(uuid,integer),ledger_approve(uuid,text),ledger_checked_approval(uuid,text),ledger_balance(uuid,text,uuid,uuid),
  ledger_contract_journal(jsonb,text,uuid,uuid,uuid,uuid),ledger_contract_audit(uuid,uuid),ledger_reserve(uuid),
  ledger_settle_reservation(uuid),ledger_reverse(uuid),ledger_reservation_consistent() FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION ledger_prepare_approval(uuid,integer),ledger_approve(uuid,text),ledger_reserve(uuid),ledger_settle_reservation(uuid),ledger_reverse(uuid) TO app_user;
