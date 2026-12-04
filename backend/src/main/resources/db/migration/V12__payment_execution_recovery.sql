-- Internal commands only: no HTTP route, scheduler, queue login or service grant is enabled here.
CREATE TABLE payment_operations (
  id uuid PRIMARY KEY, organization_id uuid NOT NULL, environment varchar(8) NOT NULL,
  payment_id uuid NOT NULL UNIQUE, merchant_provider_account_id uuid NOT NULL,
  platform_entity_id uuid NOT NULL, provider_account_id uuid NOT NULL,
  operation_kind varchar(8) NOT NULL CHECK(operation_kind='SALE'),
  amount numeric(19,4) NOT NULL CHECK(amount>0), currency varchar(3) NOT NULL,
  method varchar(40) NOT NULL CHECK(method ~ '^[A-Z][A-Z0-9_]{0,39}$'), merchant_reference varchar(200),
  request_fingerprint varchar(64) NOT NULL CHECK(request_fingerprint ~ '^[0-9a-f]{64}$'),
  routing_snapshot jsonb NOT NULL, business_deadline timestamptz NOT NULL,
  http_timeout_ms integer NOT NULL CHECK(http_timeout_ms BETWEEN 100 AND 120000),
  state varchar(24) NOT NULL DEFAULT 'CREATED' CHECK(state IN ('CREATED','PENDING','CUSTOMER_ACTION','UNKNOWN','SUCCEEDED','FAILED','CANCELLED')),
  accounting_status varchar(24) NOT NULL DEFAULT 'NOT_REQUIRED' CHECK(accounting_status IN ('NOT_REQUIRED','POSTING_REQUIRED','EXCEPTION','POSTED')),
  capture_event_id uuid REFERENCES outbox_events(id), capture_journal_id uuid REFERENCES ledger_journals(id),
  review_required boolean NOT NULL DEFAULT false, last_error_code varchar(80),
  version bigint NOT NULL DEFAULT 0, created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  FOREIGN KEY(organization_id,environment,payment_id,merchant_provider_account_id,platform_entity_id,provider_account_id,currency)
    REFERENCES payments(organization_id,environment,id,merchant_provider_account_id,platform_entity_id,provider_account_id,currency),
  UNIQUE(organization_id,environment,id),
  UNIQUE(organization_id,environment,id,platform_entity_id,provider_account_id),
  CHECK((state='SUCCEEDED')=(accounting_status<>'NOT_REQUIRED')),
  CHECK((accounting_status='POSTED')=(capture_journal_id IS NOT NULL)),
  CHECK((state='SUCCEEDED')=(capture_event_id IS NOT NULL))
);
CREATE UNIQUE INDEX ix_payment_merchant_reference ON payment_operations(organization_id,environment,merchant_reference)
  WHERE merchant_reference IS NOT NULL;
CREATE TABLE provider_attempts (
  id uuid PRIMARY KEY, organization_id uuid NOT NULL, environment varchar(8) NOT NULL,
  operation_id uuid NOT NULL UNIQUE, platform_entity_id uuid NOT NULL, provider_account_id uuid NOT NULL,
  provider_operation_id uuid NOT NULL UNIQUE, adapter_key varchar(80) NOT NULL,
  state varchar(24) NOT NULL DEFAULT 'READY' CHECK(state IN ('READY','IN_FLIGHT','RETRYABLE','PENDING','CUSTOMER_ACTION','UNKNOWN','SUCCEEDED','DECLINED','REJECTED')),
  provider_reference varchar(255), sanitized_request jsonb NOT NULL,
  first_dispatched_at timestamptz, last_observed_at timestamptz,
  version bigint NOT NULL DEFAULT 0, dispatch_task_id uuid REFERENCES worker_tasks(id), dispatch_fence bigint,
  dispatch_action varchar(8) CHECK(dispatch_action IN ('SUBMIT','QUERY')),
  provider_known boolean NOT NULL DEFAULT false,
  submission_count integer NOT NULL DEFAULT 0 CHECK(submission_count BETWEEN 0 AND 5),
  created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  FOREIGN KEY(organization_id,environment,operation_id,platform_entity_id,provider_account_id)
    REFERENCES payment_operations(organization_id,environment,id,platform_entity_id,provider_account_id),
  CHECK(state<>'SUCCEEDED' OR provider_reference IS NOT NULL)
);
CREATE TABLE provider_attempt_observations (
  id uuid PRIMARY KEY, attempt_id uuid NOT NULL REFERENCES provider_attempts(id),
  task_id uuid NOT NULL REFERENCES worker_tasks(id), fence bigint NOT NULL, attempt_version bigint NOT NULL,
  outcome varchar(32) NOT NULL CHECK(outcome IN ('CONFIRMED_SUCCESS','FINAL_DECLINE','PENDING','CUSTOMER_ACTION','TRANSIENT_FAILURE','NOT_EXECUTED','UNKNOWN','CONFIGURATION_ERROR','VALIDATION_REJECTED')),
  provider_reference varchar(255), error_code varchar(80) CHECK(error_code ~ '^[A-Z0-9_]{1,80}$'),
  accepted boolean NOT NULL, created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  UNIQUE(attempt_id,attempt_version)
);
-- Permanent receipt survives temporary response-cache cleanup. Key reuse never creates another payment.
CREATE TABLE payment_command_receipts (
  organization_id uuid NOT NULL, environment varchar(8) NOT NULL, command_key varchar(200) NOT NULL,
  request_fingerprint varchar(64) NOT NULL, operation_id uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  PRIMARY KEY(organization_id,environment,command_key),
  FOREIGN KEY(organization_id,environment,operation_id) REFERENCES payment_operations(organization_id,environment,id)
);

CREATE FUNCTION payment_execution_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP='DELETE' THEN RAISE EXCEPTION 'Immutable payment execution record' USING ERRCODE='23514'; END IF;
  IF TG_TABLE_NAME='payment_operations' AND
    (to_jsonb(NEW)-ARRAY['state','accounting_status','capture_event_id','capture_journal_id','review_required','last_error_code','version','updated_at'])
    IS DISTINCT FROM (to_jsonb(OLD)-ARRAY['state','accounting_status','capture_event_id','capture_journal_id','review_required','last_error_code','version','updated_at'])
    THEN RAISE EXCEPTION 'Immutable payment operation identity' USING ERRCODE='23514'; END IF;
  IF TG_TABLE_NAME='payment_operations' THEN
    IF (OLD.state IN ('SUCCEEDED','FAILED','CANCELLED') AND NEW.state<>OLD.state)
      OR (OLD.accounting_status='POSTED' AND NEW.accounting_status<>'POSTED')
      OR (OLD.capture_event_id IS NOT NULL AND NEW.capture_event_id IS DISTINCT FROM OLD.capture_event_id)
      OR (OLD.capture_journal_id IS NOT NULL AND NEW.capture_journal_id IS DISTINCT FROM OLD.capture_journal_id)
      THEN RAISE EXCEPTION 'Confirmed execution facts cannot regress' USING ERRCODE='23514'; END IF;
  END IF;
  IF TG_TABLE_NAME='provider_attempts' THEN
    IF ((to_jsonb(NEW)-ARRAY['state','provider_reference','first_dispatched_at','last_observed_at','version','dispatch_task_id','dispatch_fence','dispatch_action','provider_known','submission_count'])
    IS DISTINCT FROM (to_jsonb(OLD)-ARRAY['state','provider_reference','first_dispatched_at','last_observed_at','version','dispatch_task_id','dispatch_fence','dispatch_action','provider_known','submission_count'])
    OR (OLD.provider_reference IS NOT NULL AND NEW.provider_reference IS DISTINCT FROM OLD.provider_reference)
    OR (OLD.first_dispatched_at IS NOT NULL AND NEW.first_dispatched_at IS DISTINCT FROM OLD.first_dispatched_at)
    OR (OLD.provider_known AND NOT NEW.provider_known) OR NEW.submission_count<OLD.submission_count
    OR (OLD.state IN ('SUCCEEDED','DECLINED','REJECTED') AND NEW.state<>OLD.state))
    THEN RAISE EXCEPTION 'Immutable provider attempt identity' USING ERRCODE='23514'; END IF;
  END IF;
  IF TG_TABLE_NAME IN ('payment_command_receipts','provider_attempt_observations')
    THEN RAISE EXCEPTION 'Immutable execution evidence' USING ERRCODE='23514'; END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER operation_immutable BEFORE UPDATE OR DELETE ON payment_operations FOR EACH ROW EXECUTE FUNCTION payment_execution_immutable();
CREATE TRIGGER attempt_immutable BEFORE UPDATE OR DELETE ON provider_attempts FOR EACH ROW EXECUTE FUNCTION payment_execution_immutable();
CREATE TRIGGER attempt_observation_immutable BEFORE UPDATE OR DELETE ON provider_attempt_observations FOR EACH ROW EXECUTE FUNCTION payment_execution_immutable();
CREATE TRIGGER payment_receipt_immutable BEFORE UPDATE OR DELETE ON payment_command_receipts FOR EACH ROW EXECUTE FUNCTION payment_execution_immutable();
CREATE FUNCTION payment_intent_immutable() RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
  IF (NEW.amount,NEW.created_at) IS DISTINCT FROM (OLD.amount,OLD.created_at)
    AND EXISTS(SELECT 1 FROM public.payment_operations WHERE payment_id=OLD.id)
    THEN RAISE EXCEPTION 'Immutable executed intent' USING ERRCODE='23514'; END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER payment_intent_immutable BEFORE UPDATE ON payments FOR EACH ROW EXECUTE FUNCTION payment_intent_immutable();
REVOKE UPDATE(status,version,updated_at) ON payments FROM app_user;

ALTER TABLE payment_operations ENABLE ROW LEVEL SECURITY;
ALTER TABLE payment_operations FORCE ROW LEVEL SECURITY;
ALTER TABLE provider_attempts ENABLE ROW LEVEL SECURITY;
ALTER TABLE provider_attempts FORCE ROW LEVEL SECURITY;
ALTER TABLE provider_attempt_observations ENABLE ROW LEVEL SECURITY;
ALTER TABLE provider_attempt_observations FORCE ROW LEVEL SECURITY;
ALTER TABLE payment_command_receipts ENABLE ROW LEVEL SECURITY;
ALTER TABLE payment_command_receipts FORCE ROW LEVEL SECURITY;
CREATE POLICY operation_read ON payment_operations FOR SELECT USING (
  tenant_allowed(organization_id,environment,'org:payment:read') OR
  tenant_allowed(organization_id,environment,'org:payment:create') OR
  platform_allowed(platform_entity_id,environment,'platform:payment:execute'));
CREATE POLICY attempt_read ON provider_attempts FOR SELECT USING (
  tenant_allowed(organization_id,environment,'org:payment:read') OR
  platform_allowed(platform_entity_id,environment,'platform:payment:execute'));
CREATE POLICY observation_read ON provider_attempt_observations FOR SELECT USING (
  EXISTS(SELECT 1 FROM provider_attempts a WHERE a.id=attempt_id));
CREATE POLICY receipt_read ON payment_command_receipts FOR SELECT USING (
  tenant_allowed(organization_id,environment,'org:payment:create'));
GRANT SELECT ON payment_operations,provider_attempts,provider_attempt_observations,payment_command_receipts TO app_user;

CREATE FUNCTION payment_hash_field(value text) RETURNS bytea LANGUAGE sql IMMUTABLE AS $$
  SELECT CASE WHEN value IS NULL THEN int4send(-1) ELSE int4send(octet_length(convert_to(value,'UTF8')))||convert_to(value,'UTF8') END
$$;
CREATE FUNCTION payment_submit(binding uuid,value numeric,ccy text,payment_method text,merchant_ref text,
  command_key text,fingerprint text,deadline timestamptz,timeout_ms integer,worker_grant uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid:=NULLIF(current_setting('app.organization_id',true),'')::uuid; env text:=current_setting('app.environment',true);
  receipt public.payment_command_receipts; op public.payment_operations; b public.merchant_provider_accounts;
  g public.service_grants; route record; digits integer; actual_hash text; pay uuid; operation uuid; task uuid;
BEGIN
  IF public.tenant_allowed(org,env,'org:payment:create') IS NOT TRUE
    THEN RAISE EXCEPTION 'Payment create denied' USING ERRCODE='42501'; END IF;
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

-- Private gate. Locks the task then the live grant, and checks wall time after waiting for locks.
CREATE FUNCTION payment_worker(task uuid,token uuid,claim_fence bigint) RETURNS worker_tasks
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE t public.worker_tasks; g public.service_grants;
BEGIN
  SELECT * INTO t FROM public.worker_tasks WHERE id=task FOR UPDATE;
  IF NOT FOUND OR t.scope_kind<>'PLATFORM' OR t.task_type<>'PAYMENT_EXECUTE' OR t.schema_version<>1
    OR t.status<>'LEASED' OR t.lease_token IS DISTINCT FROM token OR t.fence IS DISTINCT FROM claim_fence
    OR t.service_id IS DISTINCT FROM NULLIF(current_setting('app.actor_id',true),'')::uuid
    OR t.service_grant_id IS DISTINCT FROM NULLIF(current_setting('app.service_grant_id',true),'')::uuid
    THEN RAISE EXCEPTION 'Stale worker claim' USING ERRCODE='42501'; END IF;
  SELECT * INTO g FROM public.service_grants WHERE id=t.service_grant_id FOR SHARE;
  IF NOT FOUND OR g.revoked_at IS NOT NULL OR g.expires_at<=clock_timestamp() OR t.lease_until<=clock_timestamp()
    OR current_setting('app.actor_kind',true) IS DISTINCT FROM 'SERVICE'
    OR public.platform_allowed(t.platform_entity_id,t.environment,'platform:payment:execute') IS NOT TRUE
    THEN RAISE EXCEPTION 'Worker authority expired' USING ERRCODE='42501'; END IF;
  RETURN t;
END $$;

CREATE FUNCTION payment_prepare(task uuid,token uuid,claim_fence bigint) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE t public.worker_tasks; o public.payment_operations; a public.provider_attempts; action text; eligible boolean;
BEGIN
  t:=public.payment_worker(task,token,claim_fence);
  SELECT * INTO STRICT o FROM public.payment_operations WHERE id=t.aggregate_id AND platform_entity_id=t.platform_entity_id AND environment=t.environment FOR UPDATE;
  SELECT * INTO STRICT a FROM public.provider_attempts WHERE operation_id=o.id FOR UPDATE;
  PERFORM public.payment_worker(task,token,claim_fence);
  IF o.accounting_status='POSTED' OR o.state IN ('FAILED','CANCELLED') THEN action:='ACK';
  ELSIF o.state='SUCCEEDED' THEN action:='ACCOUNTING';
  ELSE
    action:=CASE WHEN a.state IN ('READY','RETRYABLE') THEN 'SUBMIT' ELSE 'QUERY' END;
    IF action='SUBMIT' THEN
      -- New submissions recheck current sales eligibility. Querying old obligations does not.
      SELECT b.verification_status='VERIFIED' AND b.sales_enabled AND r.sales_enabled AND r.status='ACTIVE'
        AND bc.sales_enabled AND rc.sales_enabled AND o.amount BETWEEN rc.min_amount AND rc.max_amount AND z.status='ACTIVE'
        INTO eligible FROM public.merchant_provider_accounts b JOIN public.provider_accounts r ON r.id=b.provider_account_id
        JOIN public.organizations z ON z.id=b.organization_id
        JOIN public.merchant_provider_capabilities bc ON bc.merchant_provider_account_id=b.id AND bc.method=o.method AND bc.currency=o.currency
        JOIN public.provider_account_capabilities rc ON rc.provider_account_id=r.id AND rc.method=o.method AND rc.currency=o.currency
        WHERE b.id=o.merchant_provider_account_id;
      IF o.business_deadline<=clock_timestamp() OR eligible IS NOT TRUE OR a.submission_count>=5 THEN
        UPDATE public.payment_operations SET state=CASE WHEN a.submission_count>=5 THEN 'FAILED' ELSE 'CANCELLED' END,version=version+1,
          last_error_code=CASE WHEN a.submission_count>=5 THEN 'SUBMISSION_RETRY_EXHAUSTED' ELSE 'SUBMISSION_CLOSED' END,updated_at=clock_timestamp() WHERE id=o.id;
        UPDATE public.payments SET status=CASE WHEN a.submission_count>=5 THEN 'FAILED' ELSE 'CANCELLED' END,version=version+1,updated_at=clock_timestamp() WHERE id=o.payment_id;
        INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
          VALUES(gen_random_uuid(),'ORGANIZATION',o.organization_id,o.organization_id,o.environment,'PAYMENT_SUBMISSION_CLOSED',1,'PAYMENT_OPERATION',o.id,o.version+1,'SERVICE',t.service_id,t.correlation_id,jsonb_build_object('paymentId',o.payment_id));
        INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
          VALUES(gen_random_uuid(),'PLATFORM',t.platform_entity_id,t.platform_entity_id,t.environment,o.payment_id,'PAYMENT_SUBMISSION_CLOSED',CASE WHEN a.submission_count>=5 THEN 'SUBMISSION_RETRY_EXHAUSTED' ELSE 'CANCELLED_BEFORE_SUBMIT' END,'SERVICE',t.service_id,t.correlation_id);
        action:='ACK';
      ELSE
        UPDATE public.provider_attempts SET state='IN_FLIGHT',submission_count=submission_count+1,first_dispatched_at=COALESCE(first_dispatched_at,clock_timestamp()) WHERE id=a.id;
      END IF;
    END IF;
    IF action='QUERY' THEN
      SELECT r.status_enabled AND b.status_enabled AND rc.status_enabled AND bc.status_enabled INTO eligible
        FROM public.merchant_provider_accounts b JOIN public.provider_accounts r ON r.id=b.provider_account_id
        JOIN public.merchant_provider_capabilities bc ON bc.merchant_provider_account_id=b.id AND bc.method=o.method AND bc.currency=o.currency
        JOIN public.provider_account_capabilities rc ON rc.provider_account_id=r.id AND rc.method=o.method AND rc.currency=o.currency
        WHERE b.id=o.merchant_provider_account_id;
      IF eligible IS NOT TRUE THEN
        UPDATE public.worker_tasks SET status='PENDING',next_attempt_at=clock_timestamp()+interval '5 minutes',
          last_error_code='STATUS_UNAVAILABLE',lease_token=NULL,lease_until=NULL WHERE id=t.id;
        UPDATE public.payment_operations SET review_required=true,last_error_code='STATUS_UNAVAILABLE',version=version+1,updated_at=clock_timestamp() WHERE id=o.id;
        INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
          VALUES(gen_random_uuid(),'PLATFORM',t.platform_entity_id,t.platform_entity_id,t.environment,o.payment_id,'PAYMENT_STATUS_UNAVAILABLE','RETRY_PENDING','SERVICE',t.service_id,t.correlation_id);
        action:='WAIT';
      END IF;
    END IF;
    IF action IN ('SUBMIT','QUERY') THEN
      UPDATE public.provider_attempts SET version=version+1,dispatch_task_id=t.id,dispatch_fence=t.fence,dispatch_action=action,
        state=CASE WHEN action='QUERY' AND state='IN_FLIGHT' THEN 'UNKNOWN' ELSE state END WHERE id=a.id RETURNING * INTO a;
      UPDATE public.payment_operations SET review_required=true,version=version+1,updated_at=clock_timestamp()
        WHERE id=o.id AND NOT review_required AND business_deadline<=clock_timestamp();
      IF FOUND THEN
        INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
          VALUES(gen_random_uuid(),'PLATFORM',t.platform_entity_id,t.platform_entity_id,t.environment,o.payment_id,'PAYMENT_DEADLINE_REVIEW','OUTCOME_UNRESOLVED','SERVICE',t.service_id,t.correlation_id);
      END IF;
    END IF;
  END IF;
  RETURN jsonb_build_object('action',action,'operationId',o.id,'paymentId',o.payment_id,'attemptId',a.id,'providerOperationId',a.provider_operation_id,
    'accountId',a.provider_account_id,'adapter',a.adapter_key,'attemptVersion',a.version,'reference',a.provider_reference,
    'amount',a.sanitized_request->>'amount','currency',o.currency,'method',o.method,'httpTimeoutMs',o.http_timeout_ms);
END $$;

CREATE FUNCTION payment_record_result(task uuid,token uuid,claim_fence bigint,expected_version bigint,
  result_outcome text,remote_ref text,error_code text) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE t public.worker_tasks; o public.payment_operations; a public.provider_attempts; target text; conflict boolean:=false; evidence uuid;
BEGIN
  t:=public.payment_worker(task,token,claim_fence);
  SELECT * INTO STRICT o FROM public.payment_operations WHERE id=t.aggregate_id AND platform_entity_id=t.platform_entity_id AND environment=t.environment FOR UPDATE;
  SELECT * INTO STRICT a FROM public.provider_attempts WHERE operation_id=o.id FOR UPDATE;
  PERFORM public.payment_worker(task,token,claim_fence);
  IF a.version<>expected_version OR a.dispatch_task_id IS DISTINCT FROM task OR a.dispatch_fence IS DISTINCT FROM claim_fence THEN RETURN false; END IF;
  IF result_outcome IS NULL OR result_outcome NOT IN ('CONFIRMED_SUCCESS','FINAL_DECLINE','PENDING','CUSTOMER_ACTION','TRANSIENT_FAILURE','NOT_EXECUTED','UNKNOWN','CONFIGURATION_ERROR','VALIDATION_REJECTED')
    OR (remote_ref IS NOT NULL AND (btrim(remote_ref)='' OR length(remote_ref)>255))
    OR (result_outcome='CONFIRMED_SUCCESS' AND remote_ref IS NULL)
    OR (result_outcome IN ('TRANSIENT_FAILURE','NOT_EXECUTED') AND remote_ref IS NOT NULL)
    OR (error_code IS NOT NULL AND error_code !~ '^[A-Z0-9_]{1,80}$')
    OR (result_outcome IN ('FINAL_DECLINE','TRANSIENT_FAILURE','NOT_EXECUTED','UNKNOWN','CONFIGURATION_ERROR','VALIDATION_REJECTED') AND error_code IS NULL)
    THEN RAISE EXCEPTION 'Invalid normalized evidence' USING ERRCODE='22023'; END IF;
  target:=CASE result_outcome WHEN 'CONFIRMED_SUCCESS' THEN 'SUCCEEDED' WHEN 'FINAL_DECLINE' THEN 'DECLINED'
    WHEN 'TRANSIENT_FAILURE' THEN 'RETRYABLE' WHEN 'NOT_EXECUTED' THEN 'RETRYABLE' WHEN 'CONFIGURATION_ERROR' THEN 'REJECTED' WHEN 'VALIDATION_REJECTED' THEN 'REJECTED'
    ELSE result_outcome END;
  IF a.provider_reference IS NOT NULL AND remote_ref IS NOT NULL AND remote_ref<>a.provider_reference THEN conflict:=true; END IF;
  IF result_outcome='NOT_EXECUTED' AND (a.dispatch_action<>'QUERY' OR a.provider_known) THEN conflict:=true; END IF;
  IF a.state IN ('SUCCEEDED','DECLINED','REJECTED') THEN
    IF target IN ('SUCCEEDED','DECLINED','REJECTED') AND target<>a.state THEN conflict:=true; END IF;
    target:=a.state;
  ELSIF result_outcome<>'NOT_EXECUTED' AND (a.dispatch_action='QUERY' OR a.state IN ('UNKNOWN','PENDING','CUSTOMER_ACTION')) AND target IN ('RETRYABLE','REJECTED') THEN target:=a.state;
  ELSIF a.state='CUSTOMER_ACTION' AND target='PENDING' THEN target:=a.state;
  END IF;
  INSERT INTO public.provider_attempt_observations(id,attempt_id,task_id,fence,attempt_version,outcome,provider_reference,error_code,accepted)
    VALUES(gen_random_uuid(),a.id,t.id,t.fence,a.version,result_outcome,remote_ref,error_code,NOT conflict);
  IF conflict THEN
    UPDATE public.payment_operations SET review_required=true,last_error_code='CONFLICTING_PROVIDER_EVIDENCE',version=version+1,updated_at=clock_timestamp() WHERE id=o.id;
    UPDATE public.worker_tasks SET status='DEAD',last_error_code='CONFLICTING_PROVIDER_EVIDENCE',lease_token=NULL,lease_until=NULL WHERE id=t.id;
  ELSE
    UPDATE public.provider_attempts SET state=target,provider_reference=COALESCE(provider_reference,remote_ref),last_observed_at=clock_timestamp(),version=version+1,
      provider_known=provider_known OR remote_ref IS NOT NULL OR result_outcome IN ('CONFIRMED_SUCCESS','FINAL_DECLINE','PENDING','CUSTOMER_ACTION') WHERE id=a.id;
    IF target='SUCCEEDED' AND o.state<>'SUCCEEDED' THEN
      evidence:=gen_random_uuid();
      -- Stored authoritative success, not a browser return or caller-selected ledger payload.
      INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
        VALUES(evidence,'ORGANIZATION',o.organization_id,o.organization_id,o.environment,'PAYMENT_CAPTURE_CONFIRMED',1,'PAYMENT',o.payment_id,o.version+1,'SERVICE',t.service_id,t.correlation_id,
          jsonb_build_object('operationId',o.id,'attemptId',a.id,'observationVersion',a.version));
      UPDATE public.payment_operations SET state='SUCCEEDED',accounting_status='POSTING_REQUIRED',capture_event_id=evidence,version=version+1,updated_at=clock_timestamp() WHERE id=o.id;
    ELSIF o.state<>'SUCCEEDED' THEN
      UPDATE public.payment_operations SET state=CASE target WHEN 'DECLINED' THEN 'FAILED' WHEN 'REJECTED' THEN 'FAILED'
        WHEN 'RETRYABLE' THEN 'PENDING' WHEN 'IN_FLIGHT' THEN 'UNKNOWN' ELSE target END,
        last_error_code=error_code,version=version+1,updated_at=clock_timestamp() WHERE id=o.id;
    ELSE
      UPDATE public.payment_operations SET version=version+1,updated_at=clock_timestamp() WHERE id=o.id;
    END IF;
    UPDATE public.payments p SET status=CASE WHEN x.state='CUSTOMER_ACTION' THEN 'PENDING' ELSE x.state END,version=p.version+1,updated_at=clock_timestamp()
      FROM public.payment_operations x WHERE x.id=o.id AND p.id=o.payment_id;
    UPDATE public.worker_tasks SET status='PENDING',current_step=CASE WHEN target='SUCCEEDED' THEN 'ACCOUNTING' ELSE 'PROVIDER' END,
      next_attempt_at=clock_timestamp()+CASE WHEN target='SUCCEEDED' OR target IN ('DECLINED','REJECTED') THEN interval '0 seconds'
        ELSE make_interval(secs=>LEAST(300,5*GREATEST(1,t.attempts))) END,
      lease_token=NULL,lease_until=NULL,last_error_code=error_code WHERE id=t.id;
  END IF;
  INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'PLATFORM',t.platform_entity_id,t.platform_entity_id,t.environment,o.payment_id,'PAYMENT_PROVIDER_RESULT',
      CASE WHEN conflict THEN 'QUARANTINED' ELSE result_outcome END,'SERVICE',t.service_id,t.correlation_id);
  INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
    SELECT gen_random_uuid(),'ORGANIZATION',organization_id,organization_id,environment,'PAYMENT_STATE_CHANGED',1,'PAYMENT_OPERATION',id,version,'SERVICE',t.service_id,t.correlation_id,
      jsonb_build_object('paymentId',payment_id,'state',state,'reviewRequired',review_required) FROM public.payment_operations WHERE id=o.id;
  RETURN true;
END $$;

CREATE FUNCTION payment_post_capture(task uuid,token uuid,claim_fence bigint) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE t public.worker_tasks; o public.payment_operations; journal uuid;
BEGIN
  t:=public.payment_worker(task,token,claim_fence);
  SELECT * INTO STRICT o FROM public.payment_operations WHERE id=t.aggregate_id AND platform_entity_id=t.platform_entity_id AND environment=t.environment FOR UPDATE;
  IF o.state<>'SUCCEEDED' THEN RAISE EXCEPTION 'Capture not confirmed' USING ERRCODE='23514'; END IF;
  IF o.capture_journal_id IS NOT NULL THEN RETURN o.capture_journal_id; END IF;
  journal:=public.ledger_post_capture(o.capture_event_id);
  PERFORM public.payment_worker(task,token,claim_fence);
  UPDATE public.payment_operations SET accounting_status='POSTED',capture_journal_id=journal,last_error_code=NULL,version=version+1,updated_at=clock_timestamp() WHERE id=o.id;
  -- Deliberately keep the lease: acknowledgement is a separate recoverable transaction.
  RETURN journal;
END $$;
CREATE FUNCTION payment_posting_failed(task uuid,token uuid,claim_fence bigint) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE t public.worker_tasks; o public.payment_operations;
BEGIN
  t:=public.payment_worker(task,token,claim_fence);
  SELECT * INTO STRICT o FROM public.payment_operations WHERE id=t.aggregate_id AND platform_entity_id=t.platform_entity_id AND environment=t.environment FOR UPDATE;
  PERFORM public.payment_worker(task,token,claim_fence);
  IF o.state<>'SUCCEEDED' THEN RAISE EXCEPTION 'No confirmed capture to repair' USING ERRCODE='23514'; END IF;
  IF o.accounting_status='POSTED' THEN RETURN; END IF;
  UPDATE public.payment_operations SET accounting_status='EXCEPTION',last_error_code='CAPTURE_POSTING_FAILED',version=version+1,updated_at=clock_timestamp()
    WHERE id=t.aggregate_id AND state='SUCCEEDED' AND accounting_status<>'POSTED';
  UPDATE public.worker_tasks SET status='PENDING',current_step='ACCOUNTING',next_attempt_at=clock_timestamp()+interval '30 seconds',last_error_code='CAPTURE_POSTING_FAILED',lease_token=NULL,lease_until=NULL WHERE id=t.id;
  INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'PLATFORM',t.platform_entity_id,t.platform_entity_id,t.environment,t.aggregate_id,'PAYMENT_ACCOUNTING_EXCEPTION','CAPTURE_POSTING_FAILED','SERVICE',t.service_id,t.correlation_id);
END $$;
CREATE FUNCTION payment_ack(task uuid,token uuid,claim_fence bigint) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE t public.worker_tasks;
BEGIN
  t:=public.payment_worker(task,token,claim_fence);
  IF NOT EXISTS(SELECT 1 FROM public.payment_operations WHERE id=t.aggregate_id AND (accounting_status='POSTED' OR state IN ('FAILED','CANCELLED'))) THEN RETURN false; END IF;
  UPDATE public.worker_tasks SET status='DONE',lease_token=NULL,lease_until=NULL WHERE id=t.id;
  RETURN true;
END $$;
CREATE FUNCTION payment_heartbeat(task uuid,token uuid,claim_fence bigint) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
  PERFORM public.payment_worker(task,token,claim_fence);
  UPDATE public.worker_tasks SET lease_until=GREATEST(lease_until,clock_timestamp()+interval '60 seconds') WHERE id=task;
END $$;
CREATE FUNCTION payment_resume(operation uuid) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE o public.payment_operations; t public.worker_tasks; g public.service_grants;
BEGIN
  SELECT * INTO o FROM public.payment_operations WHERE id=operation;
  IF NOT FOUND OR current_setting('app.actor_kind',true) IS DISTINCT FROM 'SERVICE'
    OR public.platform_allowed(o.platform_entity_id,o.environment,'platform:payment:execute') IS NOT TRUE THEN
    RAISE EXCEPTION 'Recovery denied' USING ERRCODE='42501'; END IF;
  SELECT * INTO t FROM public.worker_tasks
    WHERE aggregate_id=o.id AND task_type='PAYMENT_EXECUTE' AND status='DEAD'
      AND service_id=NULLIF(current_setting('app.actor_id',true),'')::uuid
      AND service_grant_id=NULLIF(current_setting('app.service_grant_id',true),'')::uuid FOR UPDATE;
  IF NOT FOUND THEN RETURN false; END IF;
  SELECT * INTO g FROM public.service_grants WHERE id=t.service_grant_id FOR SHARE;
  IF NOT FOUND OR g.expires_at<=clock_timestamp() OR g.revoked_at IS NOT NULL
    OR public.platform_allowed(o.platform_entity_id,o.environment,'platform:payment:execute') IS NOT TRUE
    THEN RAISE EXCEPTION 'Recovery authority expired' USING ERRCODE='42501'; END IF;
  UPDATE public.worker_tasks SET status='PENDING',next_attempt_at=clock_timestamp(),last_error_code=NULL WHERE id=t.id;
  INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'PLATFORM',o.platform_entity_id,o.platform_entity_id,o.environment,o.id,'PAYMENT_RECOVERY_REQUESTED','SUCCESS','SERVICE',NULLIF(current_setting('app.actor_id',true),'')::uuid,current_setting('app.correlation_id',true));
  RETURN true;
END $$;

-- Unfinished command reservations must not disappear through TTL cleanup.
DROP POLICY idempotency_delete ON idempotency_keys;
CREATE POLICY idempotency_delete ON idempotency_keys FOR DELETE USING (
  idempotency_allowed(organization_id,environment,operation) AND status='SUCCEEDED' AND expires_at<clock_timestamp());

-- Settlement/funding remains a separate immutable ledger fact, never inferred from SALE success.
CREATE VIEW payment_execution_facts WITH (security_barrier=true) AS
SELECT o.id AS operation_id,o.organization_id,o.environment,o.payment_id,o.state,o.accounting_status,
  o.review_required,o.capture_journal_id,
  EXISTS(SELECT 1 FROM ledger_journals j WHERE j.payment_id=o.payment_id AND j.effect='FUNDING') AS funding_confirmed
FROM payment_operations o WHERE tenant_allowed(o.organization_id,o.environment,'org:payment:read')
  OR platform_allowed(o.platform_entity_id,o.environment,'platform:payment:execute');
GRANT SELECT ON payment_execution_facts TO app_user;

REVOKE ALL ON FUNCTION payment_execution_immutable(),payment_intent_immutable(),payment_hash_field(text),
  payment_submit(uuid,numeric,text,text,text,text,text,timestamptz,integer,uuid),payment_worker(uuid,uuid,bigint),
  payment_prepare(uuid,uuid,bigint),payment_record_result(uuid,uuid,bigint,bigint,text,text,text),
  payment_post_capture(uuid,uuid,bigint),payment_posting_failed(uuid,uuid,bigint),payment_ack(uuid,uuid,bigint),payment_heartbeat(uuid,uuid,bigint),payment_resume(uuid)
  FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION payment_submit(uuid,numeric,text,text,text,text,text,timestamptz,integer,uuid),
  payment_prepare(uuid,uuid,bigint),payment_record_result(uuid,uuid,bigint,bigint,text,text,text),
  payment_post_capture(uuid,uuid,bigint),payment_posting_failed(uuid,uuid,bigint),payment_ack(uuid,uuid,bigint),payment_heartbeat(uuid,uuid,bigint),payment_resume(uuid) TO app_user;

-- Financial task lease/state changes are available only through the narrow fenced commands.
CREATE FUNCTION payment_task_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF current_user IN ('app_user','app_worker') AND
    (NEW.task_type='PAYMENT_EXECUTE' OR (TG_OP='UPDATE' AND OLD.task_type='PAYMENT_EXECUTE'))
    THEN RAISE EXCEPTION 'Use fenced payment worker commands' USING ERRCODE='42501'; END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER payment_task_guard BEFORE INSERT OR UPDATE ON worker_tasks FOR EACH ROW EXECUTE FUNCTION payment_task_guard();
REVOKE ALL ON FUNCTION payment_task_guard() FROM PUBLIC,app_user,app_worker;

-- Wall-clock lease/grant expiry is checked after SKIP LOCKED acquires the task row.
CREATE OR REPLACE FUNCTION claim_worker_task(service uuid, kind text, seconds integer)
RETURNS TABLE(id uuid,scope_kind varchar,scope_id uuid,environment varchar,task_kind varchar,
  task_type varchar,aggregate_id uuid,service_grant_id uuid,service_id uuid,
  grant_version bigint,permissions text[],correlation_id varchar,causation_id varchar,
  lease_token uuid,lease_until timestamptz,fence bigint)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE target uuid; target_grant uuid; claim_grant public.service_grants;
BEGIN
  IF seconds IS NULL OR seconds<1 OR seconds>300 OR kind IS NULL OR kind NOT IN ('SAGA','OUTBOX') THEN
    RAISE EXCEPTION 'Invalid claim' USING ERRCODE='22023'; END IF;
  IF NOT EXISTS(SELECT 1 FROM public.worker_assignments a WHERE a.login_role=session_user AND a.service_id=service) THEN RETURN; END IF;
  SELECT t.id,t.service_grant_id INTO target,target_grant FROM public.worker_tasks t JOIN public.service_grants g ON g.id=t.service_grant_id
    WHERE t.service_id=service AND t.task_kind=kind AND t.next_attempt_at<=clock_timestamp()
      AND (t.status='PENDING' OR t.status='LEASED' AND t.lease_until<=clock_timestamp())
      AND g.revoked_at IS NULL AND g.expires_at>clock_timestamp()
      AND (t.scope_kind='PLATFORM' OR EXISTS(SELECT 1 FROM public.organizations o WHERE o.id=t.organization_id AND o.status='ACTIVE'))
    ORDER BY t.next_attempt_at,t.created_at,t.id LIMIT 1 FOR UPDATE OF t SKIP LOCKED;
  IF target IS NULL THEN RETURN; END IF;
  SELECT * INTO claim_grant FROM public.service_grants g WHERE g.id=target_grant FOR SHARE;
  IF NOT FOUND OR claim_grant.revoked_at IS NOT NULL OR claim_grant.expires_at<=clock_timestamp() THEN RETURN; END IF;
  RETURN QUERY WITH claimed AS (
    UPDATE public.worker_tasks t SET status='LEASED',lease_token=gen_random_uuid(),lease_until=clock_timestamp()+make_interval(secs=>seconds),
      fence=t.fence+1,attempts=t.attempts+1 WHERE t.id=target RETURNING t.*)
    SELECT t.id,t.scope_kind,t.scope_id,t.environment,t.task_kind,t.task_type,t.aggregate_id,
      g.id,g.service_id,g.version,g.permissions,t.correlation_id,t.causation_id,t.lease_token,t.lease_until,t.fence
    FROM claimed t JOIN public.service_grants g ON g.id=t.service_grant_id;
END $$;
