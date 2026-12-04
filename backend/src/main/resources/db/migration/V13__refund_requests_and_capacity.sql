-- Refund command/quota foundation only. Provider execution and monetary reservation stay closed.
ALTER TABLE refunds DROP CONSTRAINT refunds_status_check;
ALTER TABLE refunds ADD CHECK(status IN ('REQUESTED','APPROVED','RESERVED','PENDING','UNKNOWN','SUCCEEDED','FAILED','CANCELLED'));
ALTER TABLE refunds ADD COLUMN accounting_status varchar(24) NOT NULL DEFAULT 'NOT_REQUIRED'
  CHECK(accounting_status IN ('NOT_REQUIRED','POSTING_REQUIRED','EXCEPTION','POSTED'));
CREATE TABLE refund_requests (
  id uuid PRIMARY KEY REFERENCES refunds(id), organization_id uuid NOT NULL, environment varchar(8) NOT NULL,
  request_key varchar(200) NOT NULL, request_fingerprint varchar(64) NOT NULL CHECK(request_fingerprint ~ '^[0-9a-f]{64}$'),
  reason varchar(500) NOT NULL CHECK(length(btrim(reason))>0), requested_by uuid NOT NULL REFERENCES users(id),
  authentication_version bigint NOT NULL, membership_version bigint NOT NULL,
  original_operation_id uuid NOT NULL, original_attempt_id uuid NOT NULL REFERENCES provider_attempts(id),
  original_capture_journal_id uuid NOT NULL REFERENCES ledger_journals(id),
  original_provider_reference varchar(255) NOT NULL CHECK(length(btrim(original_provider_reference))>0),
  request_event_id uuid NOT NULL UNIQUE REFERENCES outbox_events(id),
  reservation_request_event_id uuid NOT NULL UNIQUE REFERENCES outbox_events(id),
  approval_id uuid UNIQUE REFERENCES ledger_approvals(id),
  fee_policy jsonb NOT NULL DEFAULT '{"original":"RETAIN_ORIGINAL","additional":"NO_ADDITIONAL_FEE"}'::jsonb,
  created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  FOREIGN KEY(organization_id,environment,id) REFERENCES refunds(organization_id,environment,id),
  FOREIGN KEY(organization_id,environment,original_operation_id) REFERENCES payment_operations(organization_id,environment,id),
  UNIQUE(organization_id,environment,request_key)
);
ALTER TABLE refund_requests ENABLE ROW LEVEL SECURITY;
ALTER TABLE refund_requests FORCE ROW LEVEL SECURITY;
CREATE POLICY refund_request_read ON refund_requests FOR SELECT USING (
  tenant_allowed(organization_id,environment,'org:refund:read'));
GRANT SELECT ON refund_requests TO app_user;
REVOKE INSERT ON refunds FROM app_user;

CREATE FUNCTION refund_request_immutable() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE a public.ledger_approvals; r public.refunds;
BEGIN
  IF TG_OP='DELETE' THEN RAISE EXCEPTION 'Permanent refund request' USING ERRCODE='23514'; END IF;
  IF (to_jsonb(NEW)-'approval_id') IS DISTINCT FROM (to_jsonb(OLD)-'approval_id')
    OR (OLD.approval_id IS NOT NULL AND NEW.approval_id IS DISTINCT FROM OLD.approval_id)
    THEN RAISE EXCEPTION 'Immutable refund request payload' USING ERRCODE='23514'; END IF;
  IF NEW.approval_id IS NOT NULL THEN
    SELECT * INTO STRICT r FROM public.refunds WHERE id=NEW.id;
    SELECT * INTO a FROM public.ledger_approvals WHERE id=NEW.approval_id;
    IF NOT FOUND OR a.operation<>'REFUND' OR a.organization_id<>r.organization_id OR a.environment<>r.environment
      OR a.platform_entity_id<>r.platform_entity_id OR a.evidence_event_id<>NEW.reservation_request_event_id
      OR (a.payload->>'paymentId')::uuid IS DISTINCT FROM r.payment_id
      OR (a.payload->>'bindingId')::uuid IS DISTINCT FROM r.merchant_provider_account_id
      OR (a.payload->>'providerAccountId')::uuid IS DISTINCT FROM r.provider_account_id
      OR a.payload->>'currency' IS DISTINCT FROM r.currency OR (a.payload->>'amount')::numeric IS DISTINCT FROM r.amount
      OR (a.payload->>'initiatedBy')::uuid IS DISTINCT FROM NEW.requested_by
      OR (a.payload->>'authenticationVersion')::bigint IS DISTINCT FROM NEW.authentication_version
      OR (a.payload->>'membershipVersion')::bigint IS DISTINCT FROM NEW.membership_version
      OR a.payload->>'reason' IS DISTINCT FROM NEW.reason
      THEN RAISE EXCEPTION 'Approval outside original refund request' USING ERRCODE='23514'; END IF;
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER refund_request_immutable BEFORE UPDATE OR DELETE ON refund_requests FOR EACH ROW EXECUTE FUNCTION refund_request_immutable();
CREATE FUNCTION refund_intent_immutable() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
  IF EXISTS(SELECT 1 FROM public.refund_requests WHERE id=OLD.id) AND
    ((NEW.amount,NEW.created_at) IS DISTINCT FROM (OLD.amount,OLD.created_at)
      OR (OLD.status IN ('SUCCEEDED','FAILED','CANCELLED') AND NEW.status<>OLD.status)
      OR (OLD.accounting_status='POSTED' AND NEW.accounting_status<>'POSTED'))
    THEN RAISE EXCEPTION 'Immutable refund source or terminal result' USING ERRCODE='23514'; END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER refund_intent_immutable BEFORE UPDATE ON refunds FOR EACH ROW EXECUTE FUNCTION refund_intent_immutable();

-- Private accounting projection. An attached workflow hold is never counted again as a ledger hold.
CREATE FUNCTION refund_amounts(payment uuid)
RETURNS TABLE(captured numeric,refunded numeric,reserved numeric,refundable numeric,consistent boolean,summary text)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE workflow_refunded numeric; workflow_held numeric; ledger_refunded numeric; ledger_held numeric;
BEGIN
  SELECT COALESCE(sum(j.gross),0) INTO captured FROM public.ledger_journals j
    WHERE j.payment_id=payment AND j.effect='CAPTURE'
      AND NOT EXISTS(SELECT 1 FROM public.ledger_journals reversal WHERE reversal.reverses_journal_id=j.id);
  SELECT COALESCE(sum(r.amount) FILTER(WHERE r.status='SUCCEEDED' OR attached.state='CONSUMED'),0),
    COALESCE(sum(r.amount) FILTER(WHERE r.status IN ('REQUESTED','APPROVED','RESERVED','PENDING','UNKNOWN')
      AND COALESCE(attached.state,'OPEN') NOT IN ('CONSUMED','RELEASED')),0)
    INTO workflow_refunded,workflow_held FROM public.refunds r JOIN public.refund_requests q ON q.id=r.id
      LEFT JOIN public.ledger_reservations attached ON attached.id=q.approval_id WHERE r.payment_id=payment;
  SELECT COALESCE(sum(r.amount) FILTER(WHERE r.state='CONSUMED'),0),
    COALESCE(sum(r.amount) FILTER(WHERE r.state IN ('OPEN','UNKNOWN')),0)
    INTO ledger_refunded,ledger_held FROM public.ledger_reservations r WHERE r.payment_id=payment AND r.kind='REFUND'
      AND NOT EXISTS(SELECT 1 FROM public.refund_requests q WHERE q.approval_id=r.id);
  refunded:=workflow_refunded+ledger_refunded; reserved:=workflow_held+ledger_held;
  consistent:=captured>=refunded+reserved;
  refundable:=GREATEST(0,captured-refunded-reserved);
  summary:=CASE WHEN captured>0 AND refunded=captured THEN 'FULLY_REFUNDED'
    WHEN refunded>0 THEN 'PARTIALLY_REFUNDED' ELSE 'NOT_REFUNDED' END;
  RETURN NEXT;
END $$;
CREATE FUNCTION refund_totals(payment uuid)
RETURNS TABLE(captured numeric,refunded numeric,reserved numeric,refundable numeric,consistent boolean,summary text)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE p public.payments;
BEGIN
  SELECT * INTO p FROM public.payments WHERE id=payment;
  IF NOT FOUND OR public.tenant_allowed(p.organization_id,p.environment,'org:refund:read') IS NOT TRUE THEN RETURN; END IF;
  RETURN QUERY SELECT * FROM public.refund_amounts(payment);
END $$;
CREATE VIEW merchant_refund_totals WITH (security_barrier=true) AS
  SELECT p.id AS payment_id,p.organization_id,p.environment,p.currency,t.* FROM payments p
    CROSS JOIN LATERAL refund_totals(p.id) t
    WHERE tenant_allowed(p.organization_id,p.environment,'org:refund:read');
GRANT SELECT ON merchant_refund_totals TO app_user;

CREATE FUNCTION refund_request(payment uuid,value numeric,ccy text,command_key text,request_reason text,fingerprint text) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid:=NULLIF(current_setting('app.organization_id',true),'')::uuid; env text:=current_setting('app.environment',true);
  actor uuid:=public.execution_user(); p public.payments; previous public.refund_requests; source record; totals record;
  digits integer; actual_hash text; book uuid; target uuid; request_event uuid; reserve_event uuid; eligible boolean; evidence_version bigint;
BEGIN
  IF current_setting('app.actor_kind',true) IS DISTINCT FROM 'USER'
    OR public.tenant_allowed(org,env,'org:refund:request') IS NOT TRUE
    THEN RAISE EXCEPTION 'Refund request denied' USING ERRCODE='42501'; END IF;
  IF command_key IS NULL OR length(command_key) NOT BETWEEN 1 AND 200 OR btrim(command_key)=''
    OR request_reason IS NULL OR length(request_reason)>500 OR btrim(request_reason)=''
    OR value IS NULL OR value<=0 OR value>999999999999999.9999 OR value::text IN ('NaN','Infinity','-Infinity')
    THEN RAISE EXCEPTION 'Invalid refund request' USING ERRCODE='22023'; END IF;
  SELECT minor_units INTO digits FROM public.ledger_currencies WHERE currency=ccy;
  IF digits IS NULL OR round(value,digits)<>value THEN RAISE EXCEPTION 'Invalid refund money' USING ERRCODE='22023'; END IF;
  actual_hash:=encode(sha256(public.payment_hash_field('refund:request:v1')||public.payment_hash_field(org::text)||
    public.payment_hash_field(env)||public.payment_hash_field(payment::text)||public.payment_hash_field(ccy)||
    public.payment_hash_field(round(value,digits)::text)||public.payment_hash_field(request_reason)),'hex');
  IF fingerprint IS DISTINCT FROM actual_hash THEN RAISE EXCEPTION 'Invalid refund fingerprint' USING ERRCODE='22023'; END IF;
  PERFORM pg_advisory_xact_lock(hashtextextended(org::text||'/'||env||'/refund/'||command_key,2));
  SELECT * INTO previous FROM public.refund_requests WHERE organization_id=org AND environment=env AND request_key=command_key;
  IF FOUND THEN
    IF previous.request_fingerprint<>fingerprint THEN RAISE EXCEPTION 'Refund idempotency conflict' USING ERRCODE='23505'; END IF;
    RETURN previous.id;
  END IF;
  SELECT * INTO p FROM public.payments WHERE id=payment AND organization_id=org AND environment=env;
  IF NOT FOUND THEN RAISE EXCEPTION 'Original payment unavailable' USING ERRCODE='42501'; END IF;
  SELECT id INTO book FROM public.books WHERE platform_entity_id=p.platform_entity_id AND environment=env AND currency=p.currency FOR UPDATE;
  IF book IS NULL THEN RAISE EXCEPTION 'Refund book unavailable' USING ERRCODE='23514'; END IF;
  SELECT * INTO STRICT p FROM public.payments WHERE id=payment FOR UPDATE;
  SELECT o.id AS operation_id,a.id AS attempt_id,o.capture_journal_id,a.provider_reference,o.method INTO source
    FROM public.payment_operations o JOIN public.provider_attempts a ON a.operation_id=o.id
    WHERE o.payment_id=p.id AND o.organization_id=org AND o.environment=env AND o.operation_kind='SALE'
      AND o.state='SUCCEEDED' AND o.accounting_status='POSTED' AND a.state='SUCCEEDED' AND a.provider_reference IS NOT NULL;
  IF NOT FOUND OR p.currency<>ccy THEN RAISE EXCEPTION 'Confirmed original capture/reference/currency required' USING ERRCODE='23514'; END IF;
  SELECT route.eligible INTO eligible FROM public.provider_binding_eligibility(p.merchant_provider_account_id,'REFUND',source.method,ccy,value) route;
  IF eligible IS NOT TRUE THEN RAISE EXCEPTION 'Original account refund capability unavailable' USING ERRCODE='23514'; END IF;
  SELECT * INTO totals FROM public.refund_amounts(payment);
  IF totals.consistent IS NOT TRUE OR value>totals.refundable THEN RAISE EXCEPTION 'Refund exceeds captured refundable capacity' USING ERRCODE='23514'; END IF;
  target:=gen_random_uuid(); request_event:=gen_random_uuid(); reserve_event:=gen_random_uuid();
  SELECT COALESCE(max(aggregate_version),0)+1 INTO evidence_version FROM public.outbox_events
    WHERE scope_kind='ORGANIZATION' AND scope_id=org AND environment=env AND aggregate_type='PAYMENT'
      AND aggregate_id=p.id AND event_type='LEDGER_RESERVATION_REQUESTED';
  INSERT INTO public.refunds(id,organization_id,environment,payment_id,merchant_provider_account_id,platform_entity_id,provider_account_id,currency,amount)
    VALUES(target,org,env,p.id,p.merchant_provider_account_id,p.platform_entity_id,p.provider_account_id,p.currency,value);
  INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
    VALUES(request_event,'ORGANIZATION',org,org,env,'REFUND_REQUESTED',1,'REFUND',target,0,'USER',actor,current_setting('app.correlation_id',true),
      jsonb_build_object('refundId',target,'paymentId',p.id,'amount',round(value,digits)::text,'currency',p.currency)),
    (reserve_event,'ORGANIZATION',org,org,env,'LEDGER_RESERVATION_REQUESTED',1,'PAYMENT',p.id,evidence_version,'USER',actor,current_setting('app.correlation_id',true),
      jsonb_build_object('kind','REFUND','amount',round(value,digits)::text,'currency',p.currency,'requestReference',target::text,
        'reason',request_reason,'authenticationVersion',NULLIF(current_setting('app.authentication_version',true),'')::bigint,
        'membershipVersion',NULLIF(current_setting('app.authorization_version',true),'')::bigint));
  INSERT INTO public.refund_requests(id,organization_id,environment,request_key,request_fingerprint,reason,requested_by,authentication_version,membership_version,
    original_operation_id,original_attempt_id,original_capture_journal_id,original_provider_reference,request_event_id,reservation_request_event_id)
    VALUES(target,org,env,command_key,fingerprint,request_reason,actor,NULLIF(current_setting('app.authentication_version',true),'')::bigint,
      NULLIF(current_setting('app.authorization_version',true),'')::bigint,source.operation_id,source.attempt_id,source.capture_journal_id,source.provider_reference,request_event,reserve_event);
  INSERT INTO public.audit_log(id,scope_kind,scope_id,organization_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'ORGANIZATION',org,org,env,target,'REFUND_REQUESTED','QUOTA_HELD_PENDING_APPROVAL','USER',actor,current_setting('app.correlation_id',true));
  RETURN target;
END $$;

CREATE FUNCTION refund_cancel_request(refund uuid) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid:=NULLIF(current_setting('app.organization_id',true),'')::uuid; env text:=current_setting('app.environment',true);
  r public.refunds; q public.refund_requests;
BEGIN
  IF current_setting('app.actor_kind',true) IS DISTINCT FROM 'USER' OR public.tenant_allowed(org,env,'org:refund:request') IS NOT TRUE
    THEN RAISE EXCEPTION 'Refund cancellation denied' USING ERRCODE='42501'; END IF;
  SELECT * INTO r FROM public.refunds WHERE id=refund AND organization_id=org AND environment=env;
  IF NOT FOUND THEN RAISE EXCEPTION 'Refund unavailable' USING ERRCODE='42501'; END IF;
  PERFORM 1 FROM public.books WHERE platform_entity_id=r.platform_entity_id AND environment=r.environment AND currency=r.currency FOR UPDATE;
  PERFORM 1 FROM public.payments WHERE id=r.payment_id FOR UPDATE;
  SELECT * INTO STRICT r FROM public.refunds WHERE id=refund FOR UPDATE;
  SELECT * INTO q FROM public.refund_requests WHERE id=refund FOR SHARE;
  IF NOT FOUND OR q.requested_by IS DISTINCT FROM public.execution_user() OR EXISTS(
    SELECT 1 FROM public.ledger_reservations WHERE id=q.approval_id)
    THEN RAISE EXCEPTION 'Only the maker may cancel an unreserved request' USING ERRCODE='42501'; END IF;
  IF r.status='CANCELLED' THEN RETURN false; END IF;
  IF r.status NOT IN ('REQUESTED','APPROVED') OR r.accounting_status<>'NOT_REQUIRED' THEN RAISE EXCEPTION 'Refund already progressed' USING ERRCODE='23514'; END IF;
  UPDATE public.refunds SET status='CANCELLED',version=version+1 WHERE id=refund;
  INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
    VALUES(gen_random_uuid(),'ORGANIZATION',org,org,env,'REFUND_REQUEST_CANCELLED',1,'REFUND',refund,r.version+1,'USER',public.execution_user(),current_setting('app.correlation_id',true),jsonb_build_object('refundId',refund));
  INSERT INTO public.audit_log(id,scope_kind,scope_id,organization_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'ORGANIZATION',org,org,env,refund,'REFUND_REQUEST_CANCELLED','QUOTA_RELEASED','USER',public.execution_user(),current_setting('app.correlation_id',true));
  RETURN true;
END $$;
REVOKE ALL ON FUNCTION refund_request_immutable(),refund_intent_immutable(),refund_amounts(uuid),refund_totals(uuid),
  refund_request(uuid,numeric,text,text,text,text),refund_cancel_request(uuid) FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION refund_totals(uuid),refund_request(uuid,numeric,text,text,text,text),refund_cancel_request(uuid) TO app_user;

-- Extend the single existing ledger authority path; private implementations lose all runtime EXECUTE.
ALTER FUNCTION ledger_request_payload(uuid) RENAME TO ledger_base_request_payload;
CREATE FUNCTION ledger_request_payload(evidence uuid) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE payload jsonb; r public.refunds;
BEGIN
  payload:=public.ledger_base_request_payload(evidence);
  SELECT f.* INTO r FROM public.refunds f JOIN public.refund_requests q ON q.id=f.id WHERE q.reservation_request_event_id=evidence;
  IF FOUND AND r.status IN ('CANCELLED','FAILED','SUCCEEDED') AND NOT EXISTS(
    SELECT 1 FROM public.refund_requests q JOIN public.ledger_reservations held ON held.id=q.approval_id WHERE q.id=r.id)
    THEN RAISE EXCEPTION 'Refund request no longer available for reservation' USING ERRCODE='23514'; END IF;
  RETURN payload;
END $$;
CREATE FUNCTION refund_attach_approval() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
  UPDATE public.refund_requests SET approval_id=NEW.id WHERE reservation_request_event_id=NEW.evidence_event_id;
  RETURN NEW;
END $$;
CREATE TRIGGER refund_attach_approval AFTER INSERT ON ledger_approvals FOR EACH ROW EXECUTE FUNCTION refund_attach_approval();

ALTER FUNCTION ledger_approve(uuid,text) RENAME TO ledger_base_approve;
CREATE FUNCTION ledger_approve(approval uuid,expected_hash text) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE r public.refunds; result uuid; a public.ledger_approvals;
BEGIN
  SELECT * INTO a FROM public.ledger_approvals WHERE id=approval;
  IF NOT FOUND OR current_setting('app.actor_kind',true) IS DISTINCT FROM 'USER'
    OR public.platform_allowed(a.platform_entity_id,a.environment,'platform:ledger:approve') IS NOT TRUE
    THEN RAISE EXCEPTION 'Scoped finance approval required' USING ERRCODE='42501'; END IF;
  SELECT f.* INTO r FROM public.refunds f JOIN public.refund_requests q ON q.id=f.id WHERE q.approval_id=approval;
  IF FOUND THEN
    PERFORM 1 FROM public.books WHERE platform_entity_id=r.platform_entity_id AND environment=r.environment AND currency=r.currency FOR UPDATE;
    SELECT * INTO STRICT r FROM public.refunds WHERE id=r.id FOR SHARE;
    IF r.status='CANCELLED' THEN RAISE EXCEPTION 'Cancelled refund cannot be approved' USING ERRCODE='23514'; END IF;
  END IF;
  result:=public.ledger_base_approve(approval,expected_hash);
  IF r.id IS NOT NULL THEN
    UPDATE public.refunds SET status='APPROVED',version=version+1 WHERE id=r.id AND status='REQUESTED' RETURNING * INTO r;
    IF FOUND THEN
      INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
        VALUES(gen_random_uuid(),'ORGANIZATION',r.organization_id,r.organization_id,r.environment,'REFUND_APPROVED',1,'REFUND',r.id,r.version,'USER',
          public.execution_user(),current_setting('app.correlation_id',true),jsonb_build_object('refundId',r.id,'approvalId',approval));
    END IF;
  END IF;
  RETURN result;
END $$;

ALTER FUNCTION ledger_reserve(uuid) RENAME TO ledger_base_reserve;
CREATE FUNCTION ledger_reserve(approval uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE payload jsonb; totals record; request_id uuid; result uuid;
BEGIN
  payload:=public.ledger_checked_approval(approval,'platform:ledger:post');
  IF payload->>'operation'='REFUND' AND NOT EXISTS(SELECT 1 FROM public.ledger_reservations WHERE id=approval) THEN
    SELECT * INTO totals FROM public.refund_amounts((payload->>'paymentId')::uuid);
    SELECT id INTO request_id FROM public.refund_requests WHERE approval_id=approval;
    IF totals.consistent IS NOT TRUE OR (request_id IS NULL AND (payload->>'amount')::numeric>totals.refundable)
      THEN RAISE EXCEPTION 'Refund quota already allocated' USING ERRCODE='23514'; END IF;
  END IF;
  result:=public.ledger_base_reserve(approval);
  SELECT id INTO request_id FROM public.refund_requests WHERE approval_id=approval;
  IF request_id IS NOT NULL THEN
    UPDATE public.refunds SET status='RESERVED',version=version+1 WHERE id=request_id AND status IN ('REQUESTED','APPROVED');
  END IF;
  RETURN result;
END $$;

ALTER FUNCTION ledger_settle_reservation(uuid) RENAME TO ledger_base_settle_reservation;
CREATE FUNCTION ledger_settle_reservation(evidence uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE result uuid; reservation uuid; request_id uuid; target text; accounting text; r public.refunds;
BEGIN
  result:=public.ledger_base_settle_reservation(evidence);
  SELECT aggregate_id INTO reservation FROM public.outbox_events WHERE id=evidence;
  SELECT q.id,CASE l.state WHEN 'CONSUMED' THEN 'SUCCEEDED' WHEN 'RELEASED' THEN 'FAILED' ELSE 'UNKNOWN' END
    INTO request_id,target FROM public.refund_requests q JOIN public.ledger_reservations l ON l.id=q.approval_id WHERE l.id=reservation;
  IF request_id IS NOT NULL THEN
    accounting:=CASE target WHEN 'SUCCEEDED' THEN 'POSTED' ELSE 'NOT_REQUIRED' END;
    UPDATE public.refunds SET status=target,accounting_status=accounting,version=version+1
      WHERE id=request_id AND (status IS DISTINCT FROM target OR accounting_status IS DISTINCT FROM accounting) RETURNING * INTO r;
    IF FOUND THEN
      INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
        VALUES(gen_random_uuid(),'ORGANIZATION',r.organization_id,r.organization_id,r.environment,'REFUND_ACCOUNTING_RESULT',1,'REFUND',r.id,r.version,'SERVICE',
          NULLIF(current_setting('app.actor_id',true),'')::uuid,current_setting('app.correlation_id',true),jsonb_build_object('refundId',r.id,'state',r.status));
    END IF;
  END IF;
  RETURN result;
END $$;
REVOKE ALL ON FUNCTION ledger_base_request_payload(uuid),ledger_request_payload(uuid),refund_attach_approval(),
  ledger_base_approve(uuid,text),ledger_approve(uuid,text),ledger_base_reserve(uuid),ledger_base_settle_reservation(uuid),ledger_reserve(uuid),ledger_settle_reservation(uuid)
  FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION ledger_approve(uuid,text),ledger_reserve(uuid),ledger_settle_reservation(uuid) TO app_user;

CREATE FUNCTION refund_evidence_immutable() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
  IF OLD.event_type IN ('REFUND_REQUESTED','REFUND_APPROVED','REFUND_REQUEST_CANCELLED','REFUND_ACCOUNTING_RESULT') OR EXISTS(
    SELECT 1 FROM public.refund_requests q WHERE q.request_event_id=OLD.id OR q.reservation_request_event_id=OLD.id)
    THEN RAISE EXCEPTION 'Immutable refund evidence' USING ERRCODE='23514'; END IF;
  IF TG_OP='DELETE' THEN RETURN OLD; END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER refund_evidence_immutable BEFORE UPDATE OR DELETE ON outbox_events FOR EACH ROW EXECUTE FUNCTION refund_evidence_immutable();
REVOKE ALL ON FUNCTION refund_evidence_immutable() FROM PUBLIC,app_user,app_worker;
