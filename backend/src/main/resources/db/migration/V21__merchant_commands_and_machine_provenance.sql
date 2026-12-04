-- Merchant commands preserve API_KEY identity. No HTTP caller chooses a service grant.
CREATE INDEX ix_merchant_api_key_page ON merchant_api_keys(organization_id,environment,created_at DESC,id DESC);
ALTER TABLE merchant_api_keys DROP CONSTRAINT merchant_api_keys_scopes_check;
ALTER TABLE merchant_api_keys ADD CONSTRAINT merchant_api_keys_scopes_check CHECK(
  cardinality(scopes) BETWEEN 1 AND 4 AND array_position(scopes,NULL) IS NULL
  AND scopes <@ ARRAY['org:payment:read','org:refund:read','org:payment:create','org:refund:request']::text[]
  AND scopes @> ARRAY['org:payment:read']::text[]
  AND (NOT scopes @> ARRAY['org:refund:request']::text[] OR scopes @> ARRAY['org:refund:read']::text[]));

CREATE FUNCTION merchant_command_key(permission text) RETURNS merchant_api_keys
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE k public.merchant_api_keys; org uuid:=NULLIF(current_setting('app.organization_id',true),'')::uuid;
BEGIN
  PERFORM 1 FROM public.organizations WHERE id=org AND status='ACTIVE' FOR SHARE;
  IF NOT FOUND THEN RAISE EXCEPTION 'Organization unavailable' USING ERRCODE='42501'; END IF;
  SELECT * INTO k FROM public.merchant_api_keys WHERE id=NULLIF(current_setting('app.actor_id',true),'')::uuid FOR SHARE;
  IF NOT FOUND OR current_setting('app.actor_kind',true) IS DISTINCT FROM 'API_KEY'
    OR k.revoked_at IS NOT NULL OR k.expires_at<=clock_timestamp() OR k.version IS DISTINCT FROM NULLIF(current_setting('app.authorization_version',true),'')::bigint
    OR public.tenant_allowed(org,k.environment,permission) IS NOT TRUE
    THEN RAISE EXCEPTION 'Current API key scope required' USING ERRCODE='42501'; END IF;
  RETURN k;
END $$;
CREATE TABLE merchant_execution_policies (
  organization_id uuid NOT NULL REFERENCES organizations(id),environment varchar(8) NOT NULL CHECK(environment='SANDBOX'),
  platform_entity_id uuid NOT NULL REFERENCES platform_entities(id),service_grant_id uuid NOT NULL REFERENCES service_grants(id),
  PRIMARY KEY(organization_id,environment,platform_entity_id)
);
ALTER TABLE merchant_execution_policies ENABLE ROW LEVEL SECURITY;
ALTER TABLE merchant_execution_policies FORCE ROW LEVEL SECURITY;
-- Owner-provisioned policy only, no runtime table grants or implicit service identities.
CREATE TABLE merchant_payment_commands (
  organization_id uuid NOT NULL,environment varchar(8) NOT NULL,command_key varchar(200) NOT NULL,
  request_hash varchar(64) NOT NULL CHECK(request_hash ~ '^[0-9a-f]{64}$'),payment_id uuid NOT NULL REFERENCES payments(id),
  PRIMARY KEY(organization_id,environment,command_key),
  FOREIGN KEY(organization_id,environment,payment_id) REFERENCES payments(organization_id,environment,id)
);
ALTER TABLE merchant_payment_commands ENABLE ROW LEVEL SECURITY;
ALTER TABLE merchant_payment_commands FORCE ROW LEVEL SECURITY;
CREATE FUNCTION merchant_command_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'Permanent merchant command' USING ERRCODE='23514'; END $$;
CREATE TRIGGER merchant_command_immutable BEFORE UPDATE OR DELETE ON merchant_payment_commands FOR EACH ROW EXECUTE FUNCTION merchant_command_immutable();

-- The opt-in merchant runner cannot consume LIVE or unrelated tasks even if its service ID is shared.
CREATE FUNCTION claim_merchant_execution_task(service uuid,kind text,seconds integer)
RETURNS TABLE(id uuid,scope_kind varchar,scope_id uuid,environment varchar,task_kind varchar,
  task_type varchar,aggregate_id uuid,service_grant_id uuid,service_id uuid,
  grant_version bigint,permissions text[],correlation_id varchar,causation_id varchar,
  lease_token uuid,lease_until timestamptz,fence bigint)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE target uuid;target_grant uuid;claim_grant public.service_grants;
BEGIN
  IF seconds IS NULL OR seconds<1 OR seconds>300 OR kind IS DISTINCT FROM 'SAGA' THEN
    RAISE EXCEPTION 'Invalid merchant execution claim' USING ERRCODE='22023'; END IF;
  IF NOT EXISTS(SELECT 1 FROM public.worker_assignments a WHERE a.login_role=session_user AND a.service_id=service) THEN RETURN; END IF;
  SELECT t.id,t.service_grant_id INTO target,target_grant FROM public.worker_tasks t JOIN public.service_grants g ON g.id=t.service_grant_id
    WHERE t.service_id=service AND t.task_kind=kind AND t.environment='SANDBOX' AND t.scope_kind='PLATFORM'
      AND g.scope_kind='PLATFORM' AND g.environment='SANDBOX' AND g.service_id=service
      AND t.task_type IN ('PAYMENT_EXECUTE','REFUND_EXECUTE') AND t.next_attempt_at<=clock_timestamp()
      AND (t.status='PENDING' OR t.status='LEASED' AND t.lease_until<=clock_timestamp()) AND g.revoked_at IS NULL AND g.expires_at>clock_timestamp()
    ORDER BY t.next_attempt_at,t.created_at,t.id LIMIT 1 FOR UPDATE OF t SKIP LOCKED;
  IF target IS NULL THEN RETURN; END IF;
  SELECT * INTO claim_grant FROM public.service_grants g WHERE g.id=target_grant FOR SHARE;
  IF NOT FOUND OR claim_grant.revoked_at IS NOT NULL OR claim_grant.expires_at<=clock_timestamp()
    OR claim_grant.scope_kind<>'PLATFORM' OR claim_grant.environment<>'SANDBOX' OR claim_grant.service_id<>service THEN RETURN; END IF;
  RETURN QUERY WITH claimed AS (
    UPDATE public.worker_tasks t SET status='LEASED',lease_token=gen_random_uuid(),lease_until=clock_timestamp()+make_interval(secs=>seconds),
      fence=t.fence+1,attempts=t.attempts+1 WHERE t.id=target RETURNING t.*)
    SELECT t.id,t.scope_kind,t.scope_id,t.environment,t.task_kind,t.task_type,t.aggregate_id,
      g.id,g.service_id,g.version,g.permissions,t.correlation_id,t.causation_id,t.lease_token,t.lease_until,t.fence
    FROM claimed t JOIN public.service_grants g ON g.id=t.service_grant_id;
END $$;
REVOKE ALL ON FUNCTION claim_merchant_execution_task(uuid,text,integer) FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION claim_merchant_execution_task(uuid,text,integer) TO app_worker;

ALTER TABLE refund_requests ALTER COLUMN requested_by DROP NOT NULL;
ALTER TABLE refund_requests ALTER COLUMN authentication_version DROP NOT NULL;
ALTER TABLE refund_requests ALTER COLUMN membership_version DROP NOT NULL;
ALTER TABLE refund_requests ADD COLUMN maker_kind varchar(16);
ALTER TABLE refund_requests ADD COLUMN maker_id uuid;
ALTER TABLE refund_requests ADD COLUMN maker_version bigint;
-- No update of existing immutable evidence is needed: a generated view supplies legacy USER defaults.
-- New writes are required to carry an explicit machine actor or are filled by the source trigger.
ALTER TABLE refund_requests ADD CHECK(maker_kind IS NULL OR maker_kind IN ('USER','API_KEY'));
ALTER TABLE refund_requests ADD CHECK((maker_kind IS NULL AND maker_id IS NULL AND maker_version IS NULL)
  OR (maker_kind='USER' AND maker_id=requested_by AND maker_version IS NULL)
  OR (maker_kind='API_KEY' AND maker_id IS NOT NULL AND maker_version IS NOT NULL AND maker_version>=0 AND requested_by IS NULL));
ALTER TABLE refund_requests ADD CHECK((COALESCE(maker_kind,'USER')='USER' AND requested_by IS NOT NULL AND authentication_version IS NOT NULL AND membership_version IS NOT NULL)
  OR (maker_kind='API_KEY' AND authentication_version IS NULL AND membership_version IS NULL));
ALTER TABLE ledger_approvals ALTER COLUMN initiated_by DROP NOT NULL;
ALTER TABLE ledger_approvals ADD COLUMN maker_kind varchar(16) NOT NULL DEFAULT 'USER' CHECK(maker_kind IN ('USER','API_KEY'));
ALTER TABLE ledger_approvals ADD COLUMN maker_id uuid;
ALTER TABLE ledger_approvals ADD COLUMN independence_user_id uuid REFERENCES users(id);
-- Legacy rows retain initiated_by; new API_KEY proposals supply independent issuer evidence separately.
ALTER TABLE ledger_approvals ADD CHECK(maker_kind='USER' OR (initiated_by IS NULL AND maker_id IS NOT NULL AND independence_user_id IS NOT NULL));
ALTER TABLE ledger_approvals ADD CHECK(maker_kind<>'USER' OR (initiated_by IS NOT NULL AND (maker_id IS NULL OR maker_id=initiated_by)
  AND (independence_user_id IS NULL OR independence_user_id=initiated_by)));
ALTER TABLE ledger_approvals ADD CHECK(state<>'APPROVED' OR approved_by IS DISTINCT FROM independence_user_id);
CREATE OR REPLACE FUNCTION ledger_approval_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP='DELETE' OR (to_jsonb(NEW)-ARRAY['state','approved_by','approver_auth_version','approved_at'])
    IS DISTINCT FROM (to_jsonb(OLD)-ARRAY['state','approved_by','approver_auth_version','approved_at'])
    OR OLD.state<>'PENDING' OR NEW.state<>'APPROVED'
    THEN RAISE EXCEPTION 'Immutable approval payload/transition' USING ERRCODE='23514'; END IF;
  RETURN NEW;
END $$;


CREATE OR REPLACE FUNCTION merchant_api_key_issue(key_id uuid,key_label text,prefix text,hash text,key_scopes text[],expires timestamptz) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid;
BEGIN
  org:=public.merchant_api_key_manager();
  IF key_id IS NULL OR key_label IS NULL OR length(key_label) NOT BETWEEN 1 AND 100 OR btrim(key_label)=''
    OR prefix IS DISTINCT FROM 'psh_sbx_'||replace(key_id::text,'-','') OR hash IS NULL OR hash !~ '^[0-9a-f]{64}$'
    OR key_scopes IS NULL OR cardinality(key_scopes) NOT BETWEEN 1 AND 4
    OR array_position(key_scopes,NULL) IS NOT NULL
    OR NOT key_scopes <@ ARRAY['org:payment:read','org:refund:read','org:payment:create','org:refund:request']::text[]
    OR NOT key_scopes @> ARRAY['org:payment:read']::text[]
    OR (key_scopes @> ARRAY['org:refund:request']::text[] AND NOT key_scopes @> ARRAY['org:refund:read']::text[])
    OR expires IS NULL OR NOT isfinite(expires) OR expires<=clock_timestamp() OR expires>clock_timestamp()+interval '365 days'
    THEN RAISE EXCEPTION 'Invalid merchant API key policy' USING ERRCODE='22023'; END IF;
  INSERT INTO public.merchant_api_keys(id,organization_id,environment,label,public_prefix,secret_hash,scopes,created_by,expires_at)
    VALUES(key_id,org,'SANDBOX',key_label,prefix,hash,key_scopes,public.execution_user(),expires);
  INSERT INTO public.audit_log(id,scope_kind,scope_id,organization_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'ORGANIZATION',org,org,'SANDBOX',key_id,'MERCHANT_API_KEY_ISSUED','SUCCESS','USER',public.execution_user(),current_setting('app.correlation_id',true));
  RETURN key_id;
END $$;

CREATE OR REPLACE FUNCTION tenant_allowed(org uuid, env text, permission text) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT current_setting('app.scope',true)='ORGANIZATION'
    AND org=NULLIF(current_setting('app.organization_id',true),'')::uuid AND env=current_setting('app.environment',true)
    AND public.execution_permissions() ? permission AND (
      (public.execution_identity_valid() AND EXISTS(
        SELECT 1 FROM public.organization_memberships m JOIN public.users u ON u.id=m.user_id JOIN public.organizations o ON o.id=m.organization_id
        WHERE m.organization_id=org AND m.user_id=public.execution_user() AND m.status='ACTIVE'
          AND m.version=NULLIF(current_setting('app.authorization_version',true),'')::bigint
          AND u.email_verified_at IS NOT NULL AND o.status='ACTIVE'))
      OR (current_setting('app.actor_kind',true)='SERVICE' AND EXISTS(
        SELECT 1 FROM public.service_grants g WHERE g.id=NULLIF(current_setting('app.service_grant_id',true),'')::uuid
          AND g.scope_kind='ORGANIZATION' AND g.organization_id=org AND g.environment=env
          AND g.service_id=NULLIF(current_setting('app.actor_id',true),'')::uuid
          AND g.version=NULLIF(current_setting('app.authorization_version',true),'')::bigint
          AND g.revoked_at IS NULL AND g.expires_at>statement_timestamp() AND permission=ANY(g.permissions)
          AND EXISTS(SELECT 1 FROM public.organizations o WHERE o.id=org AND o.status='ACTIVE')))
      OR (current_setting('app.actor_kind',true)='API_KEY' AND env='SANDBOX'
        AND permission IN ('org:payment:read','org:refund:read','org:payment:create','org:refund:request') AND EXISTS(
          SELECT 1 FROM public.merchant_api_keys k JOIN public.organizations o ON o.id=k.organization_id
          WHERE k.id=NULLIF(current_setting('app.actor_id',true),'')::uuid AND k.organization_id=org AND k.environment=env
            AND k.version=NULLIF(current_setting('app.authorization_version',true),'')::bigint
            AND k.revoked_at IS NULL AND k.expires_at>clock_timestamp() AND o.status='ACTIVE' AND permission=ANY(k.scopes))))
$$;


CREATE OR REPLACE FUNCTION refund_request(payment uuid,value numeric,ccy text,command_key text,request_reason text,fingerprint text) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid:=NULLIF(current_setting('app.organization_id',true),'')::uuid; env text:=current_setting('app.environment',true);
  actor_kind text:=current_setting('app.actor_kind',true); actor uuid:=NULLIF(current_setting('app.actor_id',true),'')::uuid; key public.merchant_api_keys; p public.payments; previous public.refund_requests; source record; totals record;
  digits integer; actual_hash text; book uuid; target uuid; request_event uuid; reserve_event uuid; eligible boolean; evidence_version bigint;
BEGIN
  IF actor_kind NOT IN ('USER','API_KEY') OR actor_kind IS NULL
    OR public.tenant_allowed(org,env,'org:refund:request') IS NOT TRUE
    THEN RAISE EXCEPTION 'Refund request denied' USING ERRCODE='42501'; END IF;
  IF actor_kind='API_KEY' THEN key:=public.merchant_command_key('org:refund:request'); END IF;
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
    VALUES(request_event,'ORGANIZATION',org,org,env,'REFUND_REQUESTED',1,'REFUND',target,0,actor_kind,actor,current_setting('app.correlation_id',true),
      jsonb_build_object('refundId',target,'paymentId',p.id,'amount',round(value,digits)::text,'currency',p.currency)),
    (reserve_event,'ORGANIZATION',org,org,env,'LEDGER_RESERVATION_REQUESTED',1,'PAYMENT',p.id,evidence_version,actor_kind,actor,current_setting('app.correlation_id',true),
      jsonb_build_object('kind','REFUND','amount',round(value,digits)::text,'currency',p.currency,'requestReference',target::text,
        'reason',request_reason,'makerActorKind',actor_kind,'makerActorId',actor,'makerVersion',CASE WHEN actor_kind='API_KEY' THEN key.version ELSE NULL END,
        'authenticationVersion',CASE WHEN actor_kind='USER' THEN NULLIF(current_setting('app.authentication_version',true),'')::bigint ELSE NULL END,
        'membershipVersion',CASE WHEN actor_kind='USER' THEN NULLIF(current_setting('app.authorization_version',true),'')::bigint ELSE NULL END));
  INSERT INTO public.refund_requests(id,organization_id,environment,request_key,request_fingerprint,reason,requested_by,authentication_version,membership_version,
    maker_kind,maker_id,maker_version,original_operation_id,original_attempt_id,original_capture_journal_id,original_provider_reference,request_event_id,reservation_request_event_id)
    VALUES(target,org,env,command_key,fingerprint,request_reason,CASE WHEN actor_kind='USER' THEN actor ELSE NULL END,
      CASE WHEN actor_kind='USER' THEN NULLIF(current_setting('app.authentication_version',true),'')::bigint ELSE NULL END,
      CASE WHEN actor_kind='USER' THEN NULLIF(current_setting('app.authorization_version',true),'')::bigint ELSE NULL END,
      actor_kind,actor,CASE WHEN actor_kind='API_KEY' THEN key.version ELSE NULL END,source.operation_id,source.attempt_id,source.capture_journal_id,source.provider_reference,request_event,reserve_event);
  INSERT INTO public.audit_log(id,scope_kind,scope_id,organization_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'ORGANIZATION',org,org,env,target,'REFUND_REQUESTED','QUOTA_HELD_PENDING_APPROVAL',actor_kind,actor,current_setting('app.correlation_id',true));
  RETURN target;
END $$;

CREATE OR REPLACE FUNCTION refund_request_source() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
  IF NEW.maker_kind IS NULL THEN NEW.maker_kind:='USER'; NEW.maker_id:=NEW.requested_by; END IF;
  IF (NEW.maker_kind='USER' AND (NEW.requested_by IS DISTINCT FROM NEW.maker_id OR NEW.authentication_version IS NULL OR NEW.membership_version IS NULL OR NEW.maker_version IS NOT NULL))
    OR (NEW.maker_kind='API_KEY' AND (NEW.requested_by IS NOT NULL OR NEW.authentication_version IS NOT NULL OR NEW.membership_version IS NOT NULL OR NEW.maker_version IS NULL
      OR NOT EXISTS(SELECT 1 FROM public.merchant_api_keys k WHERE k.id=NEW.maker_id AND k.organization_id=NEW.organization_id AND k.environment=NEW.environment AND k.version=NEW.maker_version)))
    THEN RAISE EXCEPTION 'Invalid refund maker identity' USING ERRCODE='23514'; END IF;
  IF NOT EXISTS(SELECT 1 FROM public.refunds r
    JOIN public.payment_operations o ON o.id=NEW.original_operation_id AND o.payment_id=r.payment_id
    JOIN public.provider_attempts a ON a.id=NEW.original_attempt_id AND a.operation_id=o.id
    JOIN public.ledger_journals j ON j.id=NEW.original_capture_journal_id AND j.id=o.capture_journal_id AND j.payment_id=r.payment_id
    JOIN public.ledger_currencies currency ON currency.currency=r.currency
    JOIN public.outbox_events request ON request.id=NEW.request_event_id
    JOIN public.outbox_events reservation ON reservation.id=NEW.reservation_request_event_id
    WHERE r.id=NEW.id AND(r.organization_id,r.environment)=(NEW.organization_id,NEW.environment)
      AND(o.organization_id,o.environment,o.platform_entity_id,o.provider_account_id,o.merchant_provider_account_id,o.currency)
        =(r.organization_id,r.environment,r.platform_entity_id,r.provider_account_id,r.merchant_provider_account_id,r.currency)
      AND o.operation_kind='SALE' AND o.state='SUCCEEDED' AND o.accounting_status='POSTED'
      AND a.state='SUCCEEDED' AND a.provider_reference=NEW.original_provider_reference AND j.effect='CAPTURE'
      AND r.amount<=j.gross AND r.amount=round(r.amount,currency.minor_units)
      AND NOT EXISTS(SELECT 1 FROM public.ledger_journals reversal WHERE reversal.reverses_journal_id=j.id)
      AND request.scope_kind='ORGANIZATION' AND request.organization_id=r.organization_id AND request.environment=r.environment
      AND request.actor_kind=NEW.maker_kind AND request.actor_id=NEW.maker_id AND request.event_type='REFUND_REQUESTED' AND request.aggregate_id=r.id
      AND reservation.scope_kind='ORGANIZATION' AND reservation.organization_id=r.organization_id AND reservation.environment=r.environment
      AND reservation.actor_kind=NEW.maker_kind AND reservation.actor_id=NEW.maker_id AND reservation.event_type='LEDGER_RESERVATION_REQUESTED'
      AND reservation.aggregate_type='PAYMENT' AND reservation.aggregate_id=r.payment_id)
    THEN RAISE EXCEPTION 'Refund request source/evidence mismatch' USING ERRCODE='23514'; END IF;
  RETURN NEW;
END $$;

CREATE OR REPLACE FUNCTION refund_request_immutable() RETURNS trigger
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
      OR (NEW.maker_kind='API_KEY' AND (a.payload->>'makerActorKind' IS DISTINCT FROM 'API_KEY'
        OR (a.payload->>'makerActorId')::uuid IS DISTINCT FROM NEW.maker_id OR (a.payload->>'makerVersion')::bigint IS DISTINCT FROM NEW.maker_version))
      OR a.payload->>'reason' IS DISTINCT FROM NEW.reason
      THEN RAISE EXCEPTION 'Approval outside original refund request' USING ERRCODE='23514'; END IF;
  END IF;
  RETURN NEW;
END $$;

CREATE OR REPLACE FUNCTION ledger_prepare_approval(evidence uuid,expires_in integer DEFAULT 900) RETURNS uuid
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
    evidence_event_id,payload,payload_hash,initiated_by,expires_at,maker_kind,maker_id,independence_user_id)
  VALUES(target,(request_payload->>'platformEntityId')::uuid,request_payload->>'environment',(request_payload->>'organizationId')::uuid,
    request_payload->>'operation',request_payload->>'requestReference',evidence,request_payload,hash,(request_payload->>'initiatedBy')::uuid,clock_timestamp()+make_interval(secs=>expires_in),
    COALESCE(request_payload->>'makerActorKind','USER'),COALESCE((request_payload->>'makerActorId')::uuid,(request_payload->>'initiatedBy')::uuid),
    COALESCE((request_payload->>'independenceUserId')::uuid,(request_payload->>'initiatedBy')::uuid));
  RETURN target;
END $$;

CREATE OR REPLACE FUNCTION ledger_base_approve(approval uuid, expected_hash text) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE a public.ledger_approvals; u public.users; authenticated timestamptz;
BEGIN
  SELECT * INTO a FROM public.ledger_approvals WHERE id=approval FOR UPDATE;
  IF NOT FOUND OR current_setting('app.actor_kind',true) IS DISTINCT FROM 'USER'
    OR public.platform_allowed(a.platform_entity_id,a.environment,'platform:ledger:approve') IS NOT TRUE
    OR expected_hash IS DISTINCT FROM a.payload_hash OR COALESCE(a.independence_user_id,a.initiated_by)=public.execution_user()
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

REVOKE ALL ON FUNCTION merchant_command_key(text),merchant_command_immutable() FROM PUBLIC,app_user,app_worker;

CREATE FUNCTION merchant_payment_create(value numeric,ccy text,payment_method text,merchant_ref text,command_key text,binding uuid DEFAULT NULL) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE k public.merchant_api_keys; previous public.merchant_payment_commands; o public.payment_operations;
  b public.merchant_provider_accounts; policy public.merchant_execution_policies; g public.service_grants;
  selected uuid; pay uuid; request_hash text; fingerprint text; digits integer; deadline timestamptz; timeout_ms integer:=5000;
BEGIN
  k:=public.merchant_command_key('org:payment:create');
  IF value IS NULL OR value<=0 OR value>999999999999999.9999 OR value::text IN ('NaN','Infinity','-Infinity')
    OR command_key IS NULL OR command_key !~ '^[A-Za-z0-9._:-]{1,200}$'
    OR payment_method IS NULL OR payment_method !~ '^[A-Z][A-Z0-9_]{0,39}$'
    OR merchant_ref IS NULL OR length(merchant_ref) NOT BETWEEN 1 AND 200 OR btrim(merchant_ref)=''
    THEN RAISE EXCEPTION 'Invalid merchant payment' USING ERRCODE='22023'; END IF;
  SELECT minor_units INTO digits FROM public.ledger_currencies WHERE currency=ccy;
  IF digits IS NULL OR value<>round(value,digits) THEN RAISE EXCEPTION 'Invalid merchant money' USING ERRCODE='22023'; END IF;
  request_hash:=encode(sha256(public.payment_hash_field('merchant:payment:v1')||public.payment_hash_field(round(value,digits)::text)||
    public.payment_hash_field(ccy)||public.payment_hash_field(payment_method)||public.payment_hash_field(merchant_ref)||public.payment_hash_field(binding::text)),'hex');
  PERFORM pg_advisory_xact_lock(hashtextextended(k.organization_id::text||'/'||k.environment||'/'||command_key,0));
  PERFORM pg_advisory_xact_lock(hashtextextended(k.organization_id::text||'/'||k.environment||'/merchant/'||command_key,21));
  SELECT * INTO previous FROM public.merchant_payment_commands WHERE organization_id=k.organization_id AND environment=k.environment AND merchant_payment_commands.command_key=merchant_payment_create.command_key;
  IF FOUND THEN
    IF previous.request_hash<>request_hash THEN RAISE EXCEPTION 'Merchant idempotency conflict' USING ERRCODE='23505'; END IF;
    RETURN previous.payment_id;
  END IF;
  -- Serializes merchant-reference aliases before selecting a new routing/policy snapshot.
  PERFORM pg_advisory_xact_lock(hashtextextended(k.organization_id::text||'/'||k.environment||'/ref/'||merchant_ref,1));
  SELECT * INTO o FROM public.payment_operations WHERE organization_id=k.organization_id AND environment=k.environment AND merchant_reference=merchant_ref;
  IF FOUND THEN selected:=COALESCE(binding,o.merchant_provider_account_id);deadline:=o.business_deadline;timeout_ms:=o.http_timeout_ms;
  ELSE
    selected:=binding;deadline:=clock_timestamp()+interval '24 hours';
    IF selected IS NULL THEN
      SELECT r.merchant_provider_account_id INTO selected FROM public.routing_rules r
        CROSS JOIN LATERAL public.provider_binding_eligibility(r.merchant_provider_account_id,'SALE',payment_method,ccy,value) eligible
        WHERE r.organization_id=k.organization_id AND r.environment=k.environment AND r.method=payment_method AND r.currency=ccy
          AND r.enabled AND eligible.eligible ORDER BY r.priority,r.id LIMIT 1;
    END IF;
  END IF;
  SELECT * INTO b FROM public.merchant_provider_accounts WHERE id=selected AND organization_id=k.organization_id AND environment=k.environment FOR SHARE;
  IF NOT FOUND THEN RAISE EXCEPTION 'No eligible merchant route' USING ERRCODE='22023'; END IF;
  SELECT * INTO policy FROM public.merchant_execution_policies WHERE organization_id=k.organization_id AND environment=k.environment AND platform_entity_id=b.platform_entity_id FOR SHARE;
  IF NOT FOUND THEN RAISE EXCEPTION 'Merchant execution not provisioned' USING ERRCODE='55000'; END IF;
  SELECT * INTO g FROM public.service_grants WHERE id=policy.service_grant_id FOR SHARE;
  IF NOT FOUND OR g.scope_kind<>'PLATFORM' OR g.platform_entity_id<>b.platform_entity_id OR g.environment<>k.environment
    OR g.revoked_at IS NOT NULL OR g.expires_at<=clock_timestamp() OR NOT EXISTS(SELECT 1 FROM public.worker_assignments WHERE service_id=g.service_id AND login_role='app_worker')
    THEN RAISE EXCEPTION 'Merchant execution unavailable' USING ERRCODE='55000'; END IF;
  fingerprint:=encode(sha256(public.payment_hash_field('payment:create:v1')||public.payment_hash_field(k.organization_id::text)||
    public.payment_hash_field(k.environment)||public.payment_hash_field(selected::text)||public.payment_hash_field(ccy)||
    public.payment_hash_field(round(value,digits)::text)||public.payment_hash_field(payment_method)||public.payment_hash_field(merchant_ref)),'hex');
  pay:=public.payment_submit(selected,value,ccy,payment_method,merchant_ref,command_key,fingerprint,deadline,timeout_ms,g.id);
  INSERT INTO public.merchant_payment_commands VALUES(k.organization_id,k.environment,command_key,request_hash,pay);
  RETURN pay;
END $$;

CREATE OR REPLACE FUNCTION ledger_request_payload(evidence uuid) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE e public.outbox_events; q public.refund_requests; r public.refunds; k public.merchant_api_keys;
  p public.payments; book uuid; env text:=current_setting('app.environment',true); payload jsonb;
BEGIN
  SELECT * INTO e FROM public.outbox_events WHERE id=evidence FOR SHARE;
  IF e.actor_kind='API_KEY' THEN
    PERFORM public.ledger_service_current('platform:ledger:post');
    SELECT * INTO q FROM public.refund_requests WHERE reservation_request_event_id=e.id AND maker_kind='API_KEY';
    IF NOT FOUND OR e.event_type<>'LEDGER_RESERVATION_REQUESTED' OR e.schema_version<>1 OR e.environment<>env
      OR e.actor_id<>q.maker_id OR e.organization_id<>q.organization_id OR e.environment<>q.environment
      THEN RAISE EXCEPTION 'Machine refund evidence required' USING ERRCODE='42501'; END IF;
    PERFORM 1 FROM public.organizations WHERE id=q.organization_id AND status='ACTIVE' FOR SHARE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Refund organization inactive' USING ERRCODE='42501'; END IF;
    SELECT * INTO k FROM public.merchant_api_keys WHERE id=q.maker_id FOR SHARE;
    IF NOT FOUND OR k.organization_id<>q.organization_id OR k.environment<>q.environment OR k.version<>q.maker_version
      OR k.revoked_at IS NOT NULL OR k.expires_at<=clock_timestamp() OR NOT k.scopes @> ARRAY['org:refund:request']::text[]
      THEN RAISE EXCEPTION 'Machine refund authority revoked' USING ERRCODE='42501'; END IF;
    SELECT * INTO STRICT r FROM public.refunds WHERE id=q.id;
    SELECT * INTO STRICT p FROM public.payments WHERE id=r.payment_id;
    IF r.status IN ('CANCELLED','FAILED','SUCCEEDED') AND NOT EXISTS(SELECT 1 FROM public.ledger_reservations WHERE id=q.approval_id)
      THEN RAISE EXCEPTION 'Refund request unavailable' USING ERRCODE='23514'; END IF;
    IF p.platform_entity_id IS DISTINCT FROM NULLIF(current_setting('app.platform_entity_id',true),'')::uuid
      OR e.aggregate_id<>p.id OR e.payload->>'kind' IS DISTINCT FROM 'REFUND'
      OR (e.payload->>'amount')::numeric IS DISTINCT FROM r.amount OR e.payload->>'currency' IS DISTINCT FROM r.currency
      OR e.payload->>'reason' IS DISTINCT FROM q.reason OR (e.payload->>'requestReference')::uuid IS DISTINCT FROM q.id
      OR e.payload->>'makerActorKind' IS DISTINCT FROM 'API_KEY' OR (e.payload->>'makerActorId')::uuid IS DISTINCT FROM k.id
      OR (e.payload->>'makerVersion')::bigint IS DISTINCT FROM q.maker_version
      THEN RAISE EXCEPTION 'Machine refund payload mismatch' USING ERRCODE='23514'; END IF;
    SELECT id INTO STRICT book FROM public.books WHERE platform_entity_id=p.platform_entity_id AND environment=r.environment AND currency=r.currency;
    RETURN jsonb_build_object('operation','REFUND','requestReference',q.id::text,'reason',q.reason,'organizationId',q.organization_id,
      'platformEntityId',p.platform_entity_id,'environment',r.environment,'bookId',book,'currency',r.currency,'amount',r.amount::text,
      'bindingId',p.merchant_provider_account_id,'providerAccountId',p.provider_account_id,'paymentId',p.id,'originalJournalId',NULL,
      'initiatedBy',NULL,'authenticationVersion',NULL,'membershipVersion',NULL,'makerActorKind','API_KEY','makerActorId',k.id,
      'makerVersion',q.maker_version,'independenceUserId',k.created_by,'refundFeePolicy','NO_ADDITIONAL_FEE','originalFeeRefundPolicy','RETAIN_ORIGINAL');
  END IF;
  payload:=public.ledger_base_request_payload(evidence);
  SELECT f.* INTO r FROM public.refunds f JOIN public.refund_requests request ON request.id=f.id WHERE request.reservation_request_event_id=evidence;
  IF FOUND AND r.status IN ('CANCELLED','FAILED','SUCCEEDED') AND NOT EXISTS(
    SELECT 1 FROM public.refund_requests request JOIN public.ledger_reservations held ON held.id=request.approval_id WHERE request.id=r.id)
    THEN RAISE EXCEPTION 'Refund request no longer available for reservation' USING ERRCODE='23514'; END IF;
  RETURN payload;
END $$;

-- Preserve the public gate OID used by existing worker functions.
CREATE FUNCTION refund_user_dispatch_authorized(refund uuid) RETURNS boolean
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT EXISTS(SELECT 1 FROM public.refunds r JOIN public.refund_requests q ON q.id=r.id
    JOIN public.ledger_approvals a ON a.id=q.approval_id JOIN public.users maker ON maker.id=q.requested_by
    JOIN public.organization_memberships m ON m.organization_id=r.organization_id AND m.user_id=maker.id
    JOIN public.users approver ON approver.id=a.approved_by
    WHERE r.id=refund AND a.state='APPROVED' AND a.expires_at>clock_timestamp()
      AND a.approved_by<>q.requested_by AND a.payload_hash=encode(sha256(convert_to(a.payload::text,'UTF8')),'hex')
      AND maker.status='ACTIVE' AND maker.email_verified_at IS NOT NULL AND maker.auth_version=q.authentication_version
      AND m.status='ACTIVE' AND m.version=q.membership_version
      AND(m.role IN ('OWNER','ADMIN','FINANCE') OR r.environment='SANDBOX' AND m.role='DEVELOPER')
      AND approver.status='ACTIVE' AND approver.email_verified_at IS NOT NULL AND approver.auth_version=a.approver_auth_version
      AND EXISTS(SELECT 1 FROM public.platform_user_roles p WHERE p.user_id=approver.id AND p.role='PLATFORM_FINANCE')
      AND(r.environment<>'LIVE' OR a.approved_at>=clock_timestamp()-interval '15 minutes'))
$$;
CREATE OR REPLACE FUNCTION refund_dispatch_authorized(refund uuid) RETURNS boolean
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT CASE WHEN EXISTS(SELECT 1 FROM public.refund_requests WHERE id=refund AND maker_kind='API_KEY') THEN EXISTS(
    SELECT 1 FROM public.refunds r JOIN public.refund_requests q ON q.id=r.id
      JOIN public.merchant_api_keys k ON k.id=q.maker_id JOIN public.organizations org ON org.id=r.organization_id
      JOIN public.ledger_approvals a ON a.id=q.approval_id JOIN public.users approver ON approver.id=a.approved_by
      WHERE r.id=refund AND k.organization_id=r.organization_id AND k.environment=r.environment AND k.version=q.maker_version
        AND k.revoked_at IS NULL AND k.expires_at>clock_timestamp() AND k.scopes @> ARRAY['org:refund:request']::text[]
        AND org.status='ACTIVE' AND a.state='APPROVED' AND a.expires_at>clock_timestamp() AND a.approved_by<>k.created_by
        AND a.maker_kind='API_KEY' AND a.maker_id=k.id AND a.independence_user_id=k.created_by
        AND a.payload->>'makerActorKind'='API_KEY' AND (a.payload->>'makerActorId')::uuid=k.id
        AND (a.payload->>'makerVersion')::bigint=k.version AND a.payload_hash=encode(sha256(convert_to(a.payload::text,'UTF8')),'hex')
        AND approver.status='ACTIVE' AND approver.email_verified_at IS NOT NULL AND approver.auth_version=a.approver_auth_version
        AND EXISTS(SELECT 1 FROM public.platform_user_roles WHERE user_id=approver.id AND role='PLATFORM_FINANCE'))
    ELSE public.refund_user_dispatch_authorized(refund) END
$$;
REVOKE ALL ON FUNCTION merchant_payment_create(numeric,text,text,text,text,uuid),refund_dispatch_authorized(uuid),refund_user_dispatch_authorized(uuid)
  FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION merchant_payment_create(numeric,text,text,text,text,uuid) TO app_user;

-- Organization-owned replacement keys may release only unreserved machine request quota.
-- This prevents credential expiry/revocation from orphaning refundable capacity.
CREATE OR REPLACE FUNCTION refund_cancel_request(refund uuid) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid:=NULLIF(current_setting('app.organization_id',true),'')::uuid;env text:=current_setting('app.environment',true);
  kind text:=current_setting('app.actor_kind',true);actor uuid:=NULLIF(current_setting('app.actor_id',true),'')::uuid;
  r public.refunds;q public.refund_requests;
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
  IF NOT FOUND OR (kind='API_KEY' AND COALESCE(q.maker_kind,'USER')<>'API_KEY')
    OR (kind='USER' AND COALESCE(q.maker_kind,'USER')<>'API_KEY' AND q.requested_by IS DISTINCT FROM public.execution_user()) THEN
    RAISE EXCEPTION 'Current request cancellation authority required' USING ERRCODE='42501'; END IF;
  IF EXISTS(SELECT 1 FROM public.ledger_reservations WHERE id=q.approval_id) THEN
    RAISE EXCEPTION 'Reserved funds cannot be cancelled by a merchant request' USING ERRCODE='23514'; END IF;
  IF r.status='CANCELLED' THEN RETURN false; END IF;
  IF r.status NOT IN ('REQUESTED','APPROVED') OR r.accounting_status<>'NOT_REQUIRED' THEN
    RAISE EXCEPTION 'Refund already progressed' USING ERRCODE='23514'; END IF;
  UPDATE public.refunds SET status='CANCELLED',version=version+1 WHERE id=refund;
  INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
    VALUES(gen_random_uuid(),'ORGANIZATION',org,org,env,'REFUND_REQUEST_CANCELLED',1,'REFUND',refund,r.version+1,kind,actor,current_setting('app.correlation_id',true),jsonb_build_object('refundId',refund));
  INSERT INTO public.audit_log(id,scope_kind,scope_id,organization_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'ORGANIZATION',org,org,env,refund,'REFUND_REQUEST_CANCELLED','QUOTA_RELEASED',kind,actor,current_setting('app.correlation_id',true));
  RETURN true;
END $$;

CREATE OR REPLACE FUNCTION payment_submit(binding uuid,value numeric,ccy text,payment_method text,merchant_ref text,
  command_key text,fingerprint text,deadline timestamptz,timeout_ms integer,worker_grant uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid:=NULLIF(current_setting('app.organization_id',true),'')::uuid; env text:=current_setting('app.environment',true);
  receipt public.payment_command_receipts; op public.payment_operations; b public.merchant_provider_accounts;
  g public.service_grants; route record; digits integer; actual_hash text; pay uuid; operation uuid; task uuid;
BEGIN
  IF public.tenant_allowed(org,env,'org:payment:create') IS NOT TRUE
    THEN RAISE EXCEPTION 'Payment create denied' USING ERRCODE='42501'; END IF;
  IF current_setting('app.actor_kind',true)='API_KEY' THEN
    PERFORM public.merchant_command_key('org:payment:create');
    IF NOT EXISTS(SELECT 1 FROM public.merchant_execution_policies policy JOIN public.merchant_provider_accounts policy_binding ON policy_binding.platform_entity_id=policy.platform_entity_id
      WHERE policy.organization_id=org AND policy.environment=env AND policy_binding.id=binding AND policy_binding.organization_id=org AND policy_binding.environment=env AND policy.service_grant_id=worker_grant) THEN
      RAISE EXCEPTION 'Unprovisioned machine worker policy' USING ERRCODE='42501'; END IF;
  END IF;
  IF command_key IS NULL OR length(command_key) NOT BETWEEN 1 AND 200 OR btrim(command_key)=''
    OR payment_method IS NULL OR payment_method !~ '^[A-Z][A-Z0-9_]{0,39}$'
    OR (merchant_ref IS NOT NULL AND (btrim(merchant_ref)='' OR length(merchant_ref)>200))
    OR value IS NULL OR value<=0 OR value>999999999999999.9999 OR value::text IN ('NaN','Infinity','-Infinity')
    OR deadline IS NULL OR NOT isfinite(deadline) OR timeout_ms IS NULL OR timeout_ms NOT BETWEEN 100 AND 120000
    THEN RAISE EXCEPTION 'Invalid payment command' USING ERRCODE='22023'; END IF;
  SELECT minor_units INTO digits FROM public.ledger_currencies WHERE currency=ccy;
  IF digits IS NULL OR round(value,digits)<>value THEN RAISE EXCEPTION 'Invalid payment currency/precision' USING ERRCODE='22023'; END IF;
  actual_hash:=encode(sha256(public.payment_hash_field('payment:create:v1')||public.payment_hash_field(org::text)||
    public.payment_hash_field(env)||public.payment_hash_field(binding::text)||public.payment_hash_field(ccy)||
    public.payment_hash_field(round(value,digits)::text)||public.payment_hash_field(payment_method)||public.payment_hash_field(merchant_ref)),'hex');
  IF fingerprint IS DISTINCT FROM actual_hash THEN RAISE EXCEPTION 'Invalid canonical fingerprint' USING ERRCODE='22023'; END IF;
  -- Serialize both same-key requests and permanent merchant-reference duplicates without broad tenant locks.
  PERFORM pg_advisory_xact_lock(hashtextextended(org::text||'/'||env||'/'||command_key,0));
  IF merchant_ref IS NOT NULL THEN PERFORM pg_advisory_xact_lock(hashtextextended(org::text||'/'||env||'/ref/'||merchant_ref,1)); END IF;
  SELECT * INTO receipt FROM public.payment_command_receipts r WHERE r.organization_id=org AND r.environment=env AND r.command_key=$6;
  IF FOUND THEN
    SELECT * INTO STRICT op FROM public.payment_operations WHERE id=receipt.operation_id;
    IF receipt.request_fingerprint<>fingerprint OR op.business_deadline<>deadline OR op.http_timeout_ms<>timeout_ms
      THEN RAISE EXCEPTION 'Idempotency conflict' USING ERRCODE='23505'; END IF;
    RETURN op.payment_id;
  END IF;
  IF merchant_ref IS NOT NULL THEN
    SELECT * INTO op FROM public.payment_operations WHERE organization_id=org AND environment=env AND merchant_reference=merchant_ref;
    IF FOUND THEN
      IF op.request_fingerprint<>fingerprint OR op.business_deadline<>deadline OR op.http_timeout_ms<>timeout_ms
        THEN RAISE EXCEPTION 'Merchant reference conflict' USING ERRCODE='23505'; END IF;
      INSERT INTO public.payment_command_receipts VALUES(org,env,command_key,fingerprint,op.id,clock_timestamp());
      RETURN op.payment_id;
    END IF;
  END IF;
  IF deadline<=clock_timestamp() THEN RAISE EXCEPTION 'Business deadline elapsed' USING ERRCODE='22023'; END IF;
  SELECT * INTO b FROM public.merchant_provider_accounts WHERE id=binding AND organization_id=org AND environment=env FOR SHARE;
  IF NOT FOUND THEN RAISE EXCEPTION 'Binding denied' USING ERRCODE='42501'; END IF;
  SELECT * INTO route FROM public.provider_binding_eligibility(binding,'SALE',payment_method,ccy,value);
  IF NOT FOUND OR route.eligible IS NOT TRUE THEN RAISE EXCEPTION 'Binding ineligible' USING ERRCODE='23514'; END IF;
  SELECT * INTO g FROM public.service_grants WHERE id=worker_grant FOR SHARE;
  IF NOT FOUND OR g.scope_kind<>'PLATFORM' OR g.platform_entity_id<>b.platform_entity_id OR g.environment<>env
    OR g.revoked_at IS NOT NULL OR g.expires_at<=clock_timestamp()
    OR NOT g.permissions @> ARRAY['platform:payment:execute','platform:task:execute','platform:ledger:post','platform:provider_secret:execute']::text[]
    THEN RAISE EXCEPTION 'Worker grant unavailable' USING ERRCODE='42501'; END IF;
  IF EXISTS(SELECT 1 FROM public.idempotency_keys k WHERE k.organization_id=org AND k.environment=env AND k.operation='payment:create' AND k.idempotency_key=command_key)
    THEN RAISE EXCEPTION 'Command key already reserved' USING ERRCODE='23505'; END IF;
  pay:=gen_random_uuid(); operation:=gen_random_uuid(); task:=gen_random_uuid();
  INSERT INTO public.payments(id,organization_id,environment,merchant_provider_account_id,platform_entity_id,provider_account_id,amount,currency)
    VALUES(pay,org,env,b.id,b.platform_entity_id,b.provider_account_id,value,ccy);
  INSERT INTO public.payment_operations(id,organization_id,environment,payment_id,merchant_provider_account_id,platform_entity_id,
    provider_account_id,operation_kind,amount,currency,method,merchant_reference,request_fingerprint,routing_snapshot,business_deadline,http_timeout_ms)
    VALUES(operation,org,env,pay,b.id,b.platform_entity_id,b.provider_account_id,'SALE',value,ccy,payment_method,merchant_ref,fingerprint,
      jsonb_build_object('version',1,'bindingId',b.id,'bindingVersion',b.version,'accountId',b.provider_account_id,'adapter',route.adapter_key,
        'externalMerchantRef',b.external_merchant_ref,'externalAccountHolderRef',b.external_account_holder_ref,'externalBalanceRef',b.external_balance_ref,
        'selection','EXPLICIT_BINDING'),deadline,timeout_ms);
  INSERT INTO public.provider_attempts(id,organization_id,environment,operation_id,platform_entity_id,provider_account_id,provider_operation_id,adapter_key,sanitized_request)
    VALUES(gen_random_uuid(),org,env,operation,b.platform_entity_id,b.provider_account_id,gen_random_uuid(),route.adapter_key,
      jsonb_build_object('version',1,'amount',round(value,digits)::text,'currency',ccy,'method',payment_method));
  INSERT INTO public.payment_command_receipts VALUES(org,env,command_key,fingerprint,operation,clock_timestamp());
  INSERT INTO public.idempotency_keys(organization_id,environment,operation,idempotency_key,request_fingerprint,status,response,expires_at)
    VALUES(org,env,'payment:create',command_key,fingerprint,'SUCCEEDED',jsonb_build_object('paymentId',pay),clock_timestamp()+interval '24 hours');
  INSERT INTO public.worker_tasks(id,scope_kind,scope_id,platform_entity_id,environment,task_kind,task_type,aggregate_id,service_grant_id,service_id,payload,schema_version,correlation_id)
    VALUES(task,'PLATFORM',b.platform_entity_id,b.platform_entity_id,env,'SAGA','PAYMENT_EXECUTE',operation,g.id,g.service_id,'{}',1,current_setting('app.correlation_id',true));
  INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
    VALUES(gen_random_uuid(),'ORGANIZATION',org,org,env,'PAYMENT_CREATED',1,'PAYMENT',pay,0,current_setting('app.actor_kind',true),NULLIF(current_setting('app.actor_id',true),'')::uuid,current_setting('app.correlation_id',true),jsonb_build_object('paymentId',pay));
  INSERT INTO public.audit_log(id,scope_kind,scope_id,organization_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'ORGANIZATION',org,org,env,pay,'PAYMENT_CREATED','SUCCESS',current_setting('app.actor_kind',true),NULLIF(current_setting('app.actor_id',true),'')::uuid,current_setting('app.correlation_id',true));
  RETURN pay;
END $$;
