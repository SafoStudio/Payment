-- Internal refund execution. No scheduler, endpoint, assignment, service grant or credential is enabled.
CREATE FUNCTION execution_worker(task uuid,token uuid,claim_fence bigint,expected_type text,permission text) RETURNS worker_tasks
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE t public.worker_tasks; g public.service_grants;
BEGIN
  SELECT * INTO t FROM public.worker_tasks WHERE id=task FOR UPDATE;
  IF NOT FOUND OR t.scope_kind<>'PLATFORM' OR t.task_kind<>'SAGA' OR t.task_type<>expected_type OR t.schema_version<>1
    OR t.status<>'LEASED' OR t.lease_token IS DISTINCT FROM token OR t.fence IS DISTINCT FROM claim_fence
    OR t.service_id IS DISTINCT FROM NULLIF(current_setting('app.actor_id',true),'')::uuid
    OR t.service_grant_id IS DISTINCT FROM NULLIF(current_setting('app.service_grant_id',true),'')::uuid
    THEN RAISE EXCEPTION 'Stale execution claim' USING ERRCODE='42501'; END IF;
  SELECT * INTO g FROM public.service_grants WHERE id=t.service_grant_id FOR SHARE;
  IF NOT FOUND OR g.revoked_at IS NOT NULL OR g.expires_at<=clock_timestamp() OR t.lease_until<=clock_timestamp()
    OR current_setting('app.actor_kind',true) IS DISTINCT FROM 'SERVICE'
    OR public.platform_allowed(t.platform_entity_id,t.environment,permission) IS NOT TRUE
    OR public.platform_allowed(t.platform_entity_id,t.environment,'platform:task:execute') IS NOT TRUE
    THEN RAISE EXCEPTION 'Execution authority expired' USING ERRCODE='42501'; END IF;
  RETURN t;
END $$;

CREATE OR REPLACE FUNCTION payment_worker(task uuid,token uuid,claim_fence bigint) RETURNS worker_tasks
LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT public.execution_worker(task,token,claim_fence,'PAYMENT_EXECUTE','platform:payment:execute')
$$;

-- One normalized transition engine for SALE and REFUND. Contradictory evidence is quarantined.
CREATE FUNCTION provider_transition(previous_state text,provider_known boolean,previous_ref text,action text,
  outcome text,remote_ref text,error_code text) RETURNS jsonb
LANGUAGE plpgsql IMMUTABLE SET search_path=pg_catalog,public AS $$
DECLARE target text; conflict boolean:=false; current_state text:=previous_state;
BEGIN
  IF outcome IS NULL OR outcome NOT IN ('CONFIRMED_SUCCESS','FINAL_DECLINE','PENDING','CUSTOMER_ACTION','TRANSIENT_FAILURE','NOT_EXECUTED','UNKNOWN','CONFIGURATION_ERROR','VALIDATION_REJECTED')
    OR (remote_ref IS NOT NULL AND (btrim(remote_ref)='' OR length(remote_ref)>255))
    OR (outcome='CONFIRMED_SUCCESS' AND remote_ref IS NULL)
    OR (outcome IN ('TRANSIENT_FAILURE','NOT_EXECUTED') AND remote_ref IS NOT NULL)
    OR (error_code IS NOT NULL AND error_code !~ '^[A-Z0-9_]{1,80}$')
    OR (outcome IN ('FINAL_DECLINE','TRANSIENT_FAILURE','NOT_EXECUTED','UNKNOWN','CONFIGURATION_ERROR','VALIDATION_REJECTED') AND error_code IS NULL)
    OR action IS NULL OR action NOT IN ('SUBMIT','QUERY') OR previous_state='READY'
    THEN RAISE EXCEPTION 'Invalid normalized provider evidence' USING ERRCODE='22023'; END IF;
  IF action='QUERY' AND current_state='IN_FLIGHT' THEN current_state:='UNKNOWN'; END IF;
  target:=CASE outcome WHEN 'CONFIRMED_SUCCESS' THEN 'SUCCEEDED' WHEN 'FINAL_DECLINE' THEN 'DECLINED'
    WHEN 'TRANSIENT_FAILURE' THEN 'RETRYABLE' WHEN 'NOT_EXECUTED' THEN 'RETRYABLE'
    WHEN 'CONFIGURATION_ERROR' THEN 'REJECTED' WHEN 'VALIDATION_REJECTED' THEN 'REJECTED' ELSE outcome END;
  IF previous_ref IS NOT NULL AND remote_ref IS NOT NULL AND previous_ref<>remote_ref THEN conflict:=true; END IF;
  IF outcome='NOT_EXECUTED' AND (action<>'QUERY' OR provider_known) THEN conflict:=true; END IF;
  IF current_state IN ('SUCCEEDED','DECLINED','REJECTED') THEN
    IF target IN ('SUCCEEDED','DECLINED','REJECTED') AND target<>current_state THEN conflict:=true; END IF;
    target:=current_state;
  ELSIF outcome<>'NOT_EXECUTED' AND (action='QUERY' OR current_state IN ('UNKNOWN','PENDING','CUSTOMER_ACTION')) AND target IN ('RETRYABLE','REJECTED') THEN target:=current_state;
  ELSIF current_state='CUSTOMER_ACTION' AND target='PENDING' THEN target:=current_state;
  END IF;
  RETURN jsonb_build_object('state',target,'accepted',NOT conflict,'reference',COALESCE(previous_ref,remote_ref),
    'known',provider_known OR remote_ref IS NOT NULL OR outcome IN ('CONFIRMED_SUCCESS','FINAL_DECLINE','PENDING','CUSTOMER_ACTION'));
END $$;

ALTER FUNCTION payment_prepare(uuid,uuid,bigint) RENAME TO payment_prepare_sale;
CREATE FUNCTION payment_prepare(task uuid,token uuid,claim_fence bigint) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE plan jsonb; metadata jsonb;
BEGIN
  plan:=public.payment_prepare_sale(task,token,claim_fence);
  SELECT routing_snapshot INTO metadata FROM public.payment_operations WHERE id=(plan->>'operationId')::uuid;
  RETURN plan||jsonb_build_object('operationKind','SALE','originalPaymentReference',NULL,'bindingMetadata',
    jsonb_strip_nulls(jsonb_build_object('bindingId',metadata->>'bindingId','externalMerchantRef',metadata->>'externalMerchantRef',
      'externalAccountHolderRef',metadata->>'externalAccountHolderRef','externalBalanceRef',metadata->>'externalBalanceRef')));
END $$;

CREATE TABLE refund_operations (
  id uuid PRIMARY KEY, refund_id uuid NOT NULL UNIQUE, organization_id uuid NOT NULL, environment varchar(8) NOT NULL,
  platform_entity_id uuid NOT NULL, provider_account_id uuid NOT NULL, payment_id uuid NOT NULL,
  merchant_provider_account_id uuid NOT NULL, amount numeric(19,4) NOT NULL CHECK(amount>0),currency varchar(3) NOT NULL,
  approval_id uuid NOT NULL UNIQUE REFERENCES ledger_approvals(id), original_operation_id uuid NOT NULL,
  original_provider_reference varchar(255) NOT NULL, method varchar(40) NOT NULL,adapter_key varchar(80) NOT NULL,
  binding_snapshot jsonb NOT NULL,business_deadline timestamptz NOT NULL,http_timeout_ms integer NOT NULL CHECK(http_timeout_ms BETWEEN 100 AND 120000),
  result_event_id uuid UNIQUE REFERENCES outbox_events(id), final_outcome varchar(16) CHECK(final_outcome IN ('SUCCEEDED','FAILED')),
  review_required boolean NOT NULL DEFAULT false,last_error_code varchar(80),version bigint NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT clock_timestamp(),updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  CHECK((result_event_id IS NULL)=(final_outcome IS NULL)),
  FOREIGN KEY(organization_id,environment,refund_id) REFERENCES refunds(organization_id,environment,id),
  FOREIGN KEY(organization_id,environment,original_operation_id) REFERENCES payment_operations(organization_id,environment,id),
  FOREIGN KEY(organization_id,environment,payment_id,merchant_provider_account_id,platform_entity_id,provider_account_id,currency)
    REFERENCES payments(organization_id,environment,id,merchant_provider_account_id,platform_entity_id,provider_account_id,currency),
  UNIQUE(organization_id,environment,id,platform_entity_id,provider_account_id)
);
CREATE TABLE refund_provider_attempts (
  id uuid PRIMARY KEY,operation_id uuid NOT NULL UNIQUE,organization_id uuid NOT NULL,environment varchar(8) NOT NULL,
  platform_entity_id uuid NOT NULL,provider_account_id uuid NOT NULL,provider_operation_id uuid NOT NULL UNIQUE,
  state varchar(24) NOT NULL DEFAULT 'READY' CHECK(state IN ('READY','IN_FLIGHT','RETRYABLE','PENDING','CUSTOMER_ACTION','UNKNOWN','SUCCEEDED','DECLINED','REJECTED')),
  provider_reference varchar(255),provider_known boolean NOT NULL DEFAULT false,
  submission_count integer NOT NULL DEFAULT 0 CHECK(submission_count BETWEEN 0 AND 5),
  dispatch_task_id uuid REFERENCES worker_tasks(id),dispatch_fence bigint,dispatch_action varchar(8) CHECK(dispatch_action IN ('SUBMIT','QUERY')),
  first_dispatched_at timestamptz,last_observed_at timestamptz,version bigint NOT NULL DEFAULT 0,
  sanitized_request jsonb NOT NULL,created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  FOREIGN KEY(organization_id,environment,operation_id,platform_entity_id,provider_account_id)
    REFERENCES refund_operations(organization_id,environment,id,platform_entity_id,provider_account_id),
  CHECK(state<>'SUCCEEDED' OR provider_reference IS NOT NULL)
);
CREATE TABLE refund_provider_observations (
  id uuid PRIMARY KEY,attempt_id uuid NOT NULL REFERENCES refund_provider_attempts(id),task_id uuid NOT NULL REFERENCES worker_tasks(id),
  fence bigint NOT NULL,attempt_version bigint NOT NULL,source_action varchar(16) NOT NULL CHECK(source_action IN ('SUBMIT','QUERY','LOCAL_POLICY')),
  outcome varchar(32) NOT NULL CHECK(outcome IN ('CONFIRMED_SUCCESS','FINAL_DECLINE','PENDING','CUSTOMER_ACTION','TRANSIENT_FAILURE','NOT_EXECUTED','UNKNOWN','CONFIGURATION_ERROR','VALIDATION_REJECTED')),
  provider_reference varchar(255),error_code varchar(80) CHECK(error_code ~ '^[A-Z0-9_]{1,80}$'),accepted boolean NOT NULL,
  created_at timestamptz NOT NULL DEFAULT clock_timestamp(),UNIQUE(attempt_id,attempt_version)
);
CREATE FUNCTION refund_execution_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP='DELETE' THEN RAISE EXCEPTION 'Immutable refund execution' USING ERRCODE='23514'; END IF;
  IF TG_TABLE_NAME='refund_operations' THEN
    IF (to_jsonb(NEW)-ARRAY['result_event_id','final_outcome','review_required','last_error_code','version','updated_at'])
      IS DISTINCT FROM(to_jsonb(OLD)-ARRAY['result_event_id','final_outcome','review_required','last_error_code','version','updated_at'])
      OR (OLD.final_outcome IS NOT NULL AND (NEW.final_outcome,NEW.result_event_id) IS DISTINCT FROM(OLD.final_outcome,OLD.result_event_id))
      THEN RAISE EXCEPTION 'Immutable refund operation source/result' USING ERRCODE='23514'; END IF;
  ELSIF TG_TABLE_NAME='refund_provider_attempts' THEN
    IF (to_jsonb(NEW)-ARRAY['state','provider_reference','provider_known','submission_count','dispatch_task_id','dispatch_fence','dispatch_action','first_dispatched_at','last_observed_at','version'])
      IS DISTINCT FROM(to_jsonb(OLD)-ARRAY['state','provider_reference','provider_known','submission_count','dispatch_task_id','dispatch_fence','dispatch_action','first_dispatched_at','last_observed_at','version'])
      OR(OLD.provider_reference IS NOT NULL AND NEW.provider_reference IS DISTINCT FROM OLD.provider_reference)
      OR(OLD.first_dispatched_at IS NOT NULL AND NEW.first_dispatched_at IS DISTINCT FROM OLD.first_dispatched_at)
      OR(OLD.provider_known AND NOT NEW.provider_known) OR NEW.submission_count<OLD.submission_count
      OR(OLD.state IN ('SUCCEEDED','DECLINED','REJECTED') AND NEW.state<>OLD.state)
      THEN RAISE EXCEPTION 'Immutable refund attempt identity/result' USING ERRCODE='23514'; END IF;
  ELSE RAISE EXCEPTION 'Immutable refund provider observation' USING ERRCODE='23514'; END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER refund_operation_immutable BEFORE UPDATE OR DELETE ON refund_operations FOR EACH ROW EXECUTE FUNCTION refund_execution_immutable();
CREATE TRIGGER refund_attempt_immutable BEFORE UPDATE OR DELETE ON refund_provider_attempts FOR EACH ROW EXECUTE FUNCTION refund_execution_immutable();
CREATE TRIGGER refund_observation_immutable BEFORE UPDATE OR DELETE ON refund_provider_observations FOR EACH ROW EXECUTE FUNCTION refund_execution_immutable();
ALTER TABLE refund_operations ENABLE ROW LEVEL SECURITY; ALTER TABLE refund_operations FORCE ROW LEVEL SECURITY;
ALTER TABLE refund_provider_attempts ENABLE ROW LEVEL SECURITY; ALTER TABLE refund_provider_attempts FORCE ROW LEVEL SECURITY;
ALTER TABLE refund_provider_observations ENABLE ROW LEVEL SECURITY; ALTER TABLE refund_provider_observations FORCE ROW LEVEL SECURITY;
CREATE POLICY refund_operation_read ON refund_operations FOR SELECT USING(tenant_allowed(organization_id,environment,'org:refund:read') OR platform_allowed(platform_entity_id,environment,'platform:refund:execute'));
CREATE POLICY refund_attempt_read ON refund_provider_attempts FOR SELECT USING(tenant_allowed(organization_id,environment,'org:refund:read') OR platform_allowed(platform_entity_id,environment,'platform:refund:execute'));
CREATE POLICY refund_observation_read ON refund_provider_observations FOR SELECT USING(EXISTS(SELECT 1 FROM refund_provider_attempts a WHERE a.id=attempt_id));
GRANT SELECT ON refund_operations,refund_provider_attempts,refund_provider_observations TO app_user;

CREATE FUNCTION refund_worker(task uuid,token uuid,claim_fence bigint) RETURNS worker_tasks
LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT public.execution_worker(task,token,claim_fence,'REFUND_EXECUTE','platform:refund:execute')
$$;
-- Only applies before a new submission. Status/accounting complete old obligations without these actors.
CREATE FUNCTION refund_dispatch_authorized(refund uuid) RETURNS boolean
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

CREATE FUNCTION refund_execute(refund uuid,deadline timestamptz,timeout_ms integer) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE r public.refunds;q public.refund_requests;g public.service_grants;existing public.refund_operations;
  source public.payment_operations; source_attempt public.provider_attempts; operation uuid;task uuid;book uuid;
BEGIN
  SELECT * INTO r FROM public.refunds WHERE id=refund;
  IF NOT FOUND OR current_setting('app.actor_kind',true) IS DISTINCT FROM 'SERVICE'
    OR public.platform_allowed(r.platform_entity_id,r.environment,'platform:refund:execute') IS NOT TRUE
    THEN RAISE EXCEPTION 'Scoped refund execution service required' USING ERRCODE='42501'; END IF;
  IF deadline IS NULL OR NOT isfinite(deadline) OR timeout_ms IS NULL OR timeout_ms NOT BETWEEN 100 AND 120000
    THEN RAISE EXCEPTION 'Invalid refund execution policy' USING ERRCODE='22023'; END IF;
  SELECT id INTO book FROM public.books WHERE platform_entity_id=r.platform_entity_id AND environment=r.environment AND currency=r.currency FOR UPDATE;
  PERFORM 1 FROM public.payments WHERE id=r.payment_id FOR UPDATE;
  SELECT * INTO STRICT r FROM public.refunds WHERE id=refund FOR UPDATE;
  SELECT * INTO g FROM public.service_grants WHERE id=NULLIF(current_setting('app.service_grant_id',true),'')::uuid FOR SHARE;
  IF NOT FOUND OR g.expires_at<=clock_timestamp() OR g.revoked_at IS NOT NULL
    OR public.platform_allowed(r.platform_entity_id,r.environment,'platform:refund:execute') IS NOT TRUE
    OR NOT g.permissions @> ARRAY['platform:refund:execute','platform:task:execute','platform:ledger:post','platform:provider_secret:execute']::text[]
    OR public.platform_allowed(r.platform_entity_id,r.environment,'platform:task:execute') IS NOT TRUE
    OR public.platform_allowed(r.platform_entity_id,r.environment,'platform:ledger:post') IS NOT TRUE
    OR public.platform_allowed(r.platform_entity_id,r.environment,'platform:provider_secret:execute') IS NOT TRUE
    THEN RAISE EXCEPTION 'Current refund worker grant required' USING ERRCODE='42501'; END IF;
  SELECT * INTO existing FROM public.refund_operations WHERE refund_id=refund;
  IF FOUND THEN
    IF existing.business_deadline<>deadline OR existing.http_timeout_ms<>timeout_ms THEN RAISE EXCEPTION 'Refund execute replay conflict' USING ERRCODE='23505'; END IF;
    RETURN existing.id;
  END IF;
  SELECT * INTO q FROM public.refund_requests WHERE id=refund FOR SHARE;
  IF NOT FOUND OR q.approval_id IS NULL OR r.status NOT IN ('APPROVED','RESERVED') OR deadline<=clock_timestamp()
    OR public.refund_dispatch_authorized(refund) IS NOT TRUE
    THEN RAISE EXCEPTION 'Current independent refund approval required' USING ERRCODE='42501'; END IF;
  IF NOT EXISTS(SELECT 1 FROM public.ledger_reservations WHERE id=q.approval_id) THEN PERFORM public.ledger_reserve(q.approval_id); END IF;
  IF NOT EXISTS(SELECT 1 FROM public.ledger_reservations WHERE id=q.approval_id AND state IN ('OPEN','UNKNOWN'))
    THEN RAISE EXCEPTION 'Refund monetary reservation required' USING ERRCODE='23514'; END IF;
  SELECT * INTO STRICT source FROM public.payment_operations WHERE id=q.original_operation_id;
  SELECT * INTO STRICT source_attempt FROM public.provider_attempts WHERE id=q.original_attempt_id;
  operation:=gen_random_uuid();task:=gen_random_uuid();
  INSERT INTO public.refund_operations(id,refund_id,organization_id,environment,platform_entity_id,provider_account_id,payment_id,merchant_provider_account_id,
    amount,currency,approval_id,original_operation_id,original_provider_reference,method,adapter_key,binding_snapshot,business_deadline,http_timeout_ms)
    VALUES(operation,r.id,r.organization_id,r.environment,r.platform_entity_id,r.provider_account_id,r.payment_id,r.merchant_provider_account_id,r.amount,r.currency,
      q.approval_id,source.id,q.original_provider_reference,source.method,source_attempt.adapter_key,source.routing_snapshot,deadline,timeout_ms);
  INSERT INTO public.refund_provider_attempts(id,operation_id,organization_id,environment,platform_entity_id,provider_account_id,provider_operation_id,sanitized_request)
    VALUES(gen_random_uuid(),operation,r.organization_id,r.environment,r.platform_entity_id,r.provider_account_id,gen_random_uuid(),
      jsonb_build_object('version',1,'refundId',r.id,'paymentId',r.payment_id,'amount',r.amount::text,'currency',r.currency,'method',source.method));
  INSERT INTO public.worker_tasks(id,scope_kind,scope_id,platform_entity_id,environment,task_kind,task_type,aggregate_id,service_grant_id,service_id,payload,schema_version,correlation_id)
    VALUES(task,'PLATFORM',r.platform_entity_id,r.platform_entity_id,r.environment,'SAGA','REFUND_EXECUTE',operation,g.id,g.service_id,'{}',1,current_setting('app.correlation_id',true));
  INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
    VALUES(gen_random_uuid(),'ORGANIZATION',r.organization_id,r.organization_id,r.environment,'REFUND_EXECUTION_SCHEDULED',1,'REFUND_OPERATION',operation,0,'SERVICE',g.service_id,
      current_setting('app.correlation_id',true),jsonb_build_object('refundId',r.id,'operationId',operation));
  INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'PLATFORM',r.platform_entity_id,r.platform_entity_id,r.environment,r.id,'REFUND_EXECUTION_SCHEDULED','FUNDS_RESERVED','SERVICE',g.service_id,current_setting('app.correlation_id',true));
  RETURN operation;
END $$;

-- A final PSP/local non-submission outcome creates one durable accounting command, not a second call.
CREATE FUNCTION refund_final_result(operation uuid,target text,error_code text) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE o public.refund_operations; event uuid;
BEGIN
  SELECT * INTO STRICT o FROM public.refund_operations WHERE id=operation;
  IF target NOT IN ('SUCCEEDED','FAILED') OR target IS NULL THEN RAISE EXCEPTION 'Invalid refund final outcome' USING ERRCODE='22023'; END IF;
  IF o.final_outcome IS NOT NULL THEN
    IF o.final_outcome<>target THEN RAISE EXCEPTION 'Conflicting final refund outcome' USING ERRCODE='23505'; END IF;
    RETURN o.result_event_id;
  END IF;
  event:=gen_random_uuid();
  INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
    VALUES(event,'ORGANIZATION',o.organization_id,o.organization_id,o.environment,CASE target WHEN 'SUCCEEDED' THEN 'RESERVATION_SUCCEEDED' ELSE 'RESERVATION_FAILED' END,
      1,'LEDGER_RESERVATION',o.approval_id,o.version+1,'SERVICE',NULLIF(current_setting('app.actor_id',true),'')::uuid,current_setting('app.correlation_id',true),
      jsonb_build_object('refundId',o.refund_id,'refundOperationId',o.id));
  UPDATE public.refund_operations SET final_outcome=target,result_event_id=event,last_error_code=error_code,version=version+1,updated_at=clock_timestamp() WHERE id=o.id;
  UPDATE public.refunds SET status=target,accounting_status='POSTING_REQUIRED',version=version+1 WHERE id=o.refund_id;
  INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'PLATFORM',o.platform_entity_id,o.platform_entity_id,o.environment,o.refund_id,'REFUND_FINAL_OUTCOME',target,'SERVICE',
      NULLIF(current_setting('app.actor_id',true),'')::uuid,current_setting('app.correlation_id',true));
  RETURN event;
END $$;

CREATE FUNCTION refund_prepare(task uuid,token uuid,claim_fence bigint) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE t public.worker_tasks;o public.refund_operations;a public.refund_provider_attempts;r public.refunds;
  action text;enabled boolean;safe_failure text;totals record;metadata jsonb;
BEGIN
  t:=public.refund_worker(task,token,claim_fence);
  SELECT * INTO STRICT o FROM public.refund_operations WHERE id=t.aggregate_id AND platform_entity_id=t.platform_entity_id AND environment=t.environment;
  PERFORM 1 FROM public.books WHERE platform_entity_id=o.platform_entity_id AND environment=o.environment AND currency=o.currency FOR UPDATE;
  PERFORM 1 FROM public.payments WHERE id=o.payment_id FOR UPDATE;
  SELECT * INTO STRICT r FROM public.refunds WHERE id=o.refund_id FOR UPDATE;
  SELECT * INTO STRICT o FROM public.refund_operations WHERE id=o.id FOR UPDATE;
  SELECT * INTO STRICT a FROM public.refund_provider_attempts WHERE operation_id=o.id FOR UPDATE;
  PERFORM public.refund_worker(task,token,claim_fence);
  IF o.final_outcome IS NOT NULL THEN
    action:=CASE WHEN r.accounting_status='POSTED' THEN 'ACK' ELSE 'ACCOUNTING' END;
  ELSE
    action:=CASE WHEN a.state IN ('READY','RETRYABLE') THEN 'SUBMIT' ELSE 'QUERY' END;
    IF action='SUBMIT' THEN
      IF a.provider_known THEN RAISE EXCEPTION 'Known refund cannot be submitted again' USING ERRCODE='23514'; END IF;
      safe_failure:=CASE WHEN a.submission_count>=5 THEN 'REFUND_RETRY_EXHAUSTED'
        WHEN o.business_deadline<=clock_timestamp() THEN 'REFUND_DEADLINE_BEFORE_SUBMISSION'
        WHEN public.refund_dispatch_authorized(r.id) IS NOT TRUE THEN 'REFUND_AUTHORIZATION_CHANGED' ELSE NULL END;
      IF safe_failure IS NOT NULL THEN
        UPDATE public.refund_provider_attempts SET state='REJECTED',version=version+1,dispatch_task_id=t.id,dispatch_fence=t.fence,
          last_observed_at=clock_timestamp() WHERE id=a.id RETURNING * INTO a;
        INSERT INTO public.refund_provider_observations(id,attempt_id,task_id,fence,attempt_version,source_action,outcome,error_code,accepted)
          VALUES(gen_random_uuid(),a.id,t.id,t.fence,a.version,'LOCAL_POLICY','VALIDATION_REJECTED',safe_failure,true);
        PERFORM public.refund_final_result(o.id,'FAILED',safe_failure);
        action:='ACCOUNTING';
      ELSE
        SELECT rc.refunds_enabled AND b.refunds_enabled AND bc.refunds_enabled AND root.refunds_enabled
          AND o.amount>0 AND o.amount<=rc.max_amount INTO enabled
          FROM public.merchant_provider_accounts b JOIN public.provider_accounts root ON root.id=b.provider_account_id
          JOIN public.provider_account_capabilities rc ON rc.provider_account_id=root.id AND rc.method=o.method AND rc.currency=o.currency
          JOIN public.merchant_provider_capabilities bc ON bc.merchant_provider_account_id=b.id AND bc.method=o.method AND bc.currency=o.currency
          WHERE b.id=o.merchant_provider_account_id;
        SELECT * INTO totals FROM public.refund_amounts(o.payment_id);
        IF totals.consistent IS NOT TRUE THEN enabled:=false; END IF;
        IF enabled IS TRUE THEN
          UPDATE public.refund_provider_attempts SET state='IN_FLIGHT',submission_count=submission_count+1,
            first_dispatched_at=COALESCE(first_dispatched_at,clock_timestamp()) WHERE id=a.id;
        ELSE action:='WAIT'; END IF;
      END IF;
    ELSIF action='QUERY' THEN
      SELECT root.status_enabled AND b.status_enabled AND rc.status_enabled AND bc.status_enabled INTO enabled
        FROM public.merchant_provider_accounts b JOIN public.provider_accounts root ON root.id=b.provider_account_id
        JOIN public.provider_account_capabilities rc ON rc.provider_account_id=root.id AND rc.method=o.method AND rc.currency=o.currency
        JOIN public.merchant_provider_capabilities bc ON bc.merchant_provider_account_id=b.id AND bc.method=o.method AND bc.currency=o.currency
        WHERE b.id=o.merchant_provider_account_id;
      IF enabled IS NOT TRUE THEN action:='WAIT'; END IF;
    END IF;
    IF action IN ('SUBMIT','QUERY') THEN
      UPDATE public.refund_provider_attempts SET version=version+1,dispatch_task_id=t.id,dispatch_fence=t.fence,dispatch_action=action,
        state=CASE WHEN action='QUERY' AND state='IN_FLIGHT' THEN 'UNKNOWN' ELSE state END WHERE id=a.id RETURNING * INTO a;
      UPDATE public.refund_operations SET review_required=review_required OR business_deadline<=clock_timestamp() WHERE id=o.id;
    ELSIF action='WAIT' THEN
      UPDATE public.worker_tasks SET status='PENDING',next_attempt_at=clock_timestamp()+interval '1 minute',last_error_code='REFUND_CAPABILITY_OR_ACCOUNTING_REVIEW',lease_token=NULL,lease_until=NULL WHERE id=t.id;
      UPDATE public.refund_operations SET review_required=true,last_error_code='REFUND_CAPABILITY_OR_ACCOUNTING_REVIEW',version=version+1,updated_at=clock_timestamp() WHERE id=o.id;
    END IF;
  END IF;
  metadata:=o.binding_snapshot;
  RETURN jsonb_build_object('action',action,'operationKind','REFUND','operationId',o.id,'paymentId',o.payment_id,'attemptId',a.id,
    'providerOperationId',a.provider_operation_id,'accountId',a.provider_account_id,'adapter',o.adapter_key,'attemptVersion',a.version,'reference',a.provider_reference,
    'originalPaymentReference',o.original_provider_reference,'amount',a.sanitized_request->>'amount','currency',o.currency,'method',o.method,'httpTimeoutMs',o.http_timeout_ms,
    'bindingMetadata',jsonb_strip_nulls(jsonb_build_object('bindingId',o.merchant_provider_account_id,'externalMerchantRef',metadata->>'externalMerchantRef',
      'externalAccountHolderRef',metadata->>'externalAccountHolderRef','externalBalanceRef',metadata->>'externalBalanceRef')));
END $$;

CREATE FUNCTION refund_record_result(task uuid,token uuid,claim_fence bigint,expected_version bigint,result_outcome text,remote_ref text,error_code text) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE t public.worker_tasks;o public.refund_operations;a public.refund_provider_attempts;transition jsonb;target text;evidence uuid;accepted boolean;
BEGIN
  t:=public.refund_worker(task,token,claim_fence);
  SELECT * INTO STRICT o FROM public.refund_operations WHERE id=t.aggregate_id AND platform_entity_id=t.platform_entity_id AND environment=t.environment;
  PERFORM 1 FROM public.books WHERE platform_entity_id=o.platform_entity_id AND environment=o.environment AND currency=o.currency FOR UPDATE;
  PERFORM 1 FROM public.payments WHERE id=o.payment_id FOR UPDATE;
  PERFORM 1 FROM public.refunds WHERE id=o.refund_id FOR UPDATE;
  SELECT * INTO STRICT o FROM public.refund_operations WHERE id=o.id FOR UPDATE;
  SELECT * INTO STRICT a FROM public.refund_provider_attempts WHERE operation_id=o.id FOR UPDATE;
  PERFORM public.refund_worker(task,token,claim_fence);
  IF a.version<>expected_version OR a.dispatch_task_id IS DISTINCT FROM task OR a.dispatch_fence IS DISTINCT FROM claim_fence THEN RETURN false; END IF;
  transition:=public.provider_transition(a.state,a.provider_known,a.provider_reference,a.dispatch_action,result_outcome,remote_ref,error_code);
  target:=transition->>'state';accepted:=(transition->>'accepted')::boolean;
  INSERT INTO public.refund_provider_observations(id,attempt_id,task_id,fence,attempt_version,source_action,outcome,provider_reference,error_code,accepted)
    VALUES(gen_random_uuid(),a.id,t.id,t.fence,a.version,a.dispatch_action,result_outcome,remote_ref,error_code,accepted);
  IF NOT accepted THEN
    UPDATE public.refund_operations SET review_required=true,last_error_code='CONFLICTING_REFUND_EVIDENCE',version=version+1,updated_at=clock_timestamp() WHERE id=o.id;
    UPDATE public.worker_tasks SET status='DEAD',last_error_code='CONFLICTING_REFUND_EVIDENCE',lease_token=NULL,lease_until=NULL WHERE id=t.id;
  ELSE
    UPDATE public.refund_provider_attempts SET state=target,provider_reference=transition->>'reference',provider_known=(transition->>'known')::boolean,
      last_observed_at=clock_timestamp(),version=version+1 WHERE id=a.id;
    IF target IN ('SUCCEEDED','DECLINED','REJECTED') THEN
      PERFORM public.refund_final_result(o.id,CASE WHEN target='SUCCEEDED' THEN 'SUCCEEDED' ELSE 'FAILED' END,error_code);
    ELSE
      UPDATE public.refunds SET status=CASE WHEN target='PENDING' OR target='CUSTOMER_ACTION' OR target='RETRYABLE' THEN 'PENDING' ELSE 'UNKNOWN' END,version=version+1 WHERE id=o.refund_id;
      UPDATE public.refund_operations SET last_error_code=error_code,version=version+1,updated_at=clock_timestamp() WHERE id=o.id;
      IF target IN ('UNKNOWN','PENDING','CUSTOMER_ACTION') THEN
        evidence:=gen_random_uuid();
        INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
          VALUES(evidence,'ORGANIZATION',o.organization_id,o.organization_id,o.environment,'RESERVATION_UNKNOWN',1,'LEDGER_RESERVATION',o.approval_id,o.version+1,
            'SERVICE',t.service_id,t.correlation_id,jsonb_build_object('refundOperationId',o.id));
        -- Uncertainty never needs a posting grant to remain durable; this only tightens the hold.
        UPDATE public.ledger_reservations SET state='UNKNOWN' WHERE id=o.approval_id AND state='OPEN';
      END IF;
    END IF;
    UPDATE public.worker_tasks SET status='PENDING',current_step=CASE WHEN target IN ('SUCCEEDED','DECLINED','REJECTED') THEN 'ACCOUNTING' ELSE 'PROVIDER' END,
      next_attempt_at=clock_timestamp()+CASE WHEN target IN ('SUCCEEDED','DECLINED','REJECTED') THEN interval '0 seconds' ELSE make_interval(secs=>LEAST(300,5*GREATEST(1,t.attempts))) END,
      last_error_code=error_code,lease_token=NULL,lease_until=NULL WHERE id=t.id;
  END IF;
  INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'PLATFORM',t.platform_entity_id,t.platform_entity_id,t.environment,o.refund_id,'REFUND_PROVIDER_RESULT',CASE WHEN accepted THEN result_outcome ELSE 'QUARANTINED' END,'SERVICE',t.service_id,t.correlation_id);
  INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
    SELECT gen_random_uuid(),'ORGANIZATION',organization_id,organization_id,environment,'REFUND_PROVIDER_RESULT',1,'REFUND_OPERATION',id,version,'SERVICE',t.service_id,t.correlation_id,
      jsonb_build_object('refundId',refund_id,'outcome',result_outcome,'accepted',accepted) FROM public.refund_operations WHERE id=o.id;
  RETURN true;
END $$;

CREATE OR REPLACE FUNCTION payment_record_result(task uuid,token uuid,claim_fence bigint,expected_version bigint,
  result_outcome text,remote_ref text,error_code text) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE t public.worker_tasks; o public.payment_operations; a public.provider_attempts; target text; conflict boolean:=false; evidence uuid; transition jsonb;
BEGIN
  t:=public.payment_worker(task,token,claim_fence);
  SELECT * INTO STRICT o FROM public.payment_operations WHERE id=t.aggregate_id AND platform_entity_id=t.platform_entity_id AND environment=t.environment FOR UPDATE;
  SELECT * INTO STRICT a FROM public.provider_attempts WHERE operation_id=o.id FOR UPDATE;
  PERFORM public.payment_worker(task,token,claim_fence);
  IF a.version<>expected_version OR a.dispatch_task_id IS DISTINCT FROM task OR a.dispatch_fence IS DISTINCT FROM claim_fence THEN RETURN false; END IF;
  transition:=public.provider_transition(a.state,a.provider_known,a.provider_reference,a.dispatch_action,result_outcome,remote_ref,error_code);
  target:=transition->>'state'; conflict:=NOT(transition->>'accepted')::boolean;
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


-- Remote failure does not release quota until the held funds are released by accounting.
CREATE OR REPLACE FUNCTION refund_amounts(payment uuid)
RETURNS TABLE(captured numeric,refunded numeric,reserved numeric,refundable numeric,consistent boolean,summary text)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE workflow_refunded numeric;workflow_held numeric;ledger_refunded numeric;ledger_held numeric;
BEGIN
  SELECT COALESCE(sum(j.gross),0) INTO captured FROM public.ledger_journals j WHERE j.payment_id=payment AND j.effect='CAPTURE'
    AND NOT EXISTS(SELECT 1 FROM public.ledger_journals reversal WHERE reversal.reverses_journal_id=j.id);
  SELECT COALESCE(sum(r.amount) FILTER(WHERE r.status='SUCCEEDED' OR attached.state='CONSUMED'),0),
    COALESCE(sum(r.amount) FILTER(WHERE (r.status IN ('REQUESTED','APPROVED','RESERVED','PENDING','UNKNOWN')
      OR r.status='FAILED' AND r.accounting_status IN ('POSTING_REQUIRED','EXCEPTION')) AND COALESCE(attached.state,'OPEN') NOT IN ('CONSUMED','RELEASED')),0)
    INTO workflow_refunded,workflow_held FROM public.refunds r JOIN public.refund_requests q ON q.id=r.id
      LEFT JOIN public.ledger_reservations attached ON attached.id=q.approval_id WHERE r.payment_id=payment;
  SELECT COALESCE(sum(r.amount) FILTER(WHERE r.state='CONSUMED'),0),COALESCE(sum(r.amount) FILTER(WHERE r.state IN ('OPEN','UNKNOWN')),0)
    INTO ledger_refunded,ledger_held FROM public.ledger_reservations r WHERE r.payment_id=payment AND r.kind='REFUND'
      AND NOT EXISTS(SELECT 1 FROM public.refund_requests q WHERE q.approval_id=r.id);
  refunded:=workflow_refunded+ledger_refunded;reserved:=workflow_held+ledger_held;consistent:=captured>=refunded+reserved;
  refundable:=GREATEST(0,captured-refunded-reserved);
  summary:=CASE WHEN captured>0 AND refunded=captured THEN 'FULLY_REFUNDED' WHEN refunded>0 THEN 'PARTIALLY_REFUNDED' ELSE 'NOT_REFUNDED' END;
  RETURN NEXT;
END $$;

CREATE FUNCTION refund_apply_result(evidence uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE result uuid;reservation uuid;request_id uuid;target text;accounting text;r public.refunds;o public.refund_operations;
BEGIN
  SELECT aggregate_id INTO reservation FROM public.outbox_events WHERE id=evidence;
  SELECT * INTO o FROM public.refund_operations WHERE approval_id=reservation;
  IF FOUND AND o.result_event_id IS DISTINCT FROM evidence THEN RAISE EXCEPTION 'Refund evidence does not match stored outcome' USING ERRCODE='23514'; END IF;
  result:=public.ledger_base_settle_reservation(evidence);
  SELECT q.id,CASE l.state WHEN 'CONSUMED' THEN 'SUCCEEDED' WHEN 'RELEASED' THEN 'FAILED' ELSE 'UNKNOWN' END
    INTO request_id,target FROM public.refund_requests q JOIN public.ledger_reservations l ON l.id=q.approval_id WHERE l.id=reservation;
  IF request_id IS NOT NULL THEN
    accounting:=CASE WHEN target='SUCCEEDED' OR target='FAILED' AND o.id IS NOT NULL THEN 'POSTED' ELSE 'NOT_REQUIRED' END;
    UPDATE public.refunds SET status=target,accounting_status=accounting,version=version+1
      WHERE id=request_id AND(status IS DISTINCT FROM target OR accounting_status IS DISTINCT FROM accounting) RETURNING * INTO r;
    IF FOUND THEN
      INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
        VALUES(gen_random_uuid(),'ORGANIZATION',r.organization_id,r.organization_id,r.environment,'REFUND_ACCOUNTING_RESULT',1,'REFUND',r.id,r.version,'SERVICE',
          NULLIF(current_setting('app.actor_id',true),'')::uuid,current_setting('app.correlation_id',true),jsonb_build_object('refundId',r.id,'state',r.status));
    END IF;
  END IF;
  RETURN result;
END $$;
CREATE OR REPLACE FUNCTION ledger_settle_reservation(evidence uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
  PERFORM public.ledger_service_current('platform:ledger:post');
  IF EXISTS(SELECT 1 FROM public.refund_operations o JOIN public.outbox_events e ON e.aggregate_id=o.approval_id WHERE e.id=evidence)
    THEN RAISE EXCEPTION 'Use fenced refund accounting command' USING ERRCODE='42501'; END IF;
  RETURN public.refund_apply_result(evidence);
END $$;

CREATE FUNCTION refund_post(task uuid,token uuid,claim_fence bigint) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE t public.worker_tasks;o public.refund_operations;r public.refunds;journal uuid;
BEGIN
  t:=public.refund_worker(task,token,claim_fence);
  SELECT * INTO STRICT o FROM public.refund_operations WHERE id=t.aggregate_id AND platform_entity_id=t.platform_entity_id AND environment=t.environment;
  PERFORM 1 FROM public.books WHERE platform_entity_id=o.platform_entity_id AND environment=o.environment AND currency=o.currency FOR UPDATE;
  PERFORM 1 FROM public.payments WHERE id=o.payment_id FOR UPDATE;
  SELECT * INTO STRICT r FROM public.refunds WHERE id=o.refund_id FOR UPDATE;
  SELECT * INTO STRICT o FROM public.refund_operations WHERE id=o.id FOR UPDATE;
  PERFORM public.refund_worker(task,token,claim_fence);
  IF o.final_outcome IS NULL THEN RAISE EXCEPTION 'Refund final outcome not confirmed' USING ERRCODE='23514'; END IF;
  IF r.accounting_status='POSTED' THEN
    SELECT final_journal_id INTO journal FROM public.ledger_reservations WHERE id=o.approval_id;
    RETURN journal;
  END IF;
  PERFORM public.refund_apply_result(o.result_event_id);
  PERFORM public.refund_worker(task,token,claim_fence);
  UPDATE public.refund_operations SET last_error_code=NULL,review_required=false,version=version+1,updated_at=clock_timestamp()
    WHERE id=o.id AND last_error_code='REFUND_POSTING_FAILED';
  SELECT final_journal_id INTO STRICT journal FROM public.ledger_reservations WHERE id=o.approval_id;
  RETURN journal;
END $$;
CREATE FUNCTION refund_posting_failed(task uuid,token uuid,claim_fence bigint) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE t public.worker_tasks;o public.refund_operations;r public.refunds;
BEGIN
  t:=public.refund_worker(task,token,claim_fence);
  SELECT * INTO STRICT o FROM public.refund_operations WHERE id=t.aggregate_id AND platform_entity_id=t.platform_entity_id AND environment=t.environment;
  PERFORM 1 FROM public.books WHERE platform_entity_id=o.platform_entity_id AND environment=o.environment AND currency=o.currency FOR UPDATE;
  SELECT * INTO STRICT r FROM public.refunds WHERE id=o.refund_id FOR UPDATE;
  SELECT * INTO STRICT o FROM public.refund_operations WHERE id=o.id FOR UPDATE;
  PERFORM public.refund_worker(task,token,claim_fence);
  IF o.final_outcome IS NULL THEN RAISE EXCEPTION 'No confirmed refund result to repair' USING ERRCODE='23514'; END IF;
  IF r.accounting_status='POSTED' THEN RETURN; END IF;
  UPDATE public.refunds SET accounting_status='EXCEPTION',version=version+1 WHERE id=r.id;
  UPDATE public.refund_operations SET review_required=true,last_error_code='REFUND_POSTING_FAILED',version=version+1,updated_at=clock_timestamp() WHERE id=o.id;
  UPDATE public.worker_tasks SET status='PENDING',current_step='ACCOUNTING',next_attempt_at=clock_timestamp()+interval '30 seconds',last_error_code='REFUND_POSTING_FAILED',lease_token=NULL,lease_until=NULL WHERE id=t.id;
  INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'PLATFORM',o.platform_entity_id,o.platform_entity_id,o.environment,o.refund_id,'REFUND_ACCOUNTING_EXCEPTION','REFUND_POSTING_FAILED','SERVICE',t.service_id,t.correlation_id);
END $$;
CREATE FUNCTION refund_ack(task uuid,token uuid,claim_fence bigint) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE t public.worker_tasks;
BEGIN
  t:=public.refund_worker(task,token,claim_fence);
  IF NOT EXISTS(SELECT 1 FROM public.refund_operations o JOIN public.refunds r ON r.id=o.refund_id JOIN public.ledger_reservations reservation ON reservation.id=o.approval_id
    WHERE o.id=t.aggregate_id AND r.accounting_status='POSTED'
      AND(o.final_outcome='SUCCEEDED' AND reservation.state='CONSUMED' OR o.final_outcome='FAILED' AND reservation.state='RELEASED')) THEN RETURN false; END IF;
  UPDATE public.worker_tasks SET status='DONE',lease_token=NULL,lease_until=NULL WHERE id=t.id;
  RETURN true;
END $$;
CREATE FUNCTION refund_heartbeat(task uuid,token uuid,claim_fence bigint) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
  PERFORM public.refund_worker(task,token,claim_fence);
  UPDATE public.worker_tasks SET lease_until=GREATEST(lease_until,clock_timestamp()+interval '60 seconds') WHERE id=task;
END $$;
CREATE FUNCTION refund_resume(operation uuid) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE o public.refund_operations;t public.worker_tasks;g public.service_grants;
BEGIN
  SELECT * INTO o FROM public.refund_operations WHERE id=operation;
  IF NOT FOUND OR current_setting('app.actor_kind',true) IS DISTINCT FROM 'SERVICE'
    OR public.platform_allowed(o.platform_entity_id,o.environment,'platform:refund:execute') IS NOT TRUE
    THEN RAISE EXCEPTION 'Refund recovery denied' USING ERRCODE='42501'; END IF;
  SELECT * INTO t FROM public.worker_tasks WHERE aggregate_id=operation AND task_type='REFUND_EXECUTE' AND status='DEAD'
    AND service_id=NULLIF(current_setting('app.actor_id',true),'')::uuid
    AND service_grant_id=NULLIF(current_setting('app.service_grant_id',true),'')::uuid FOR UPDATE;
  IF NOT FOUND THEN RETURN false; END IF;
  SELECT * INTO g FROM public.service_grants WHERE id=t.service_grant_id FOR SHARE;
  IF NOT FOUND OR g.expires_at<=clock_timestamp() OR g.revoked_at IS NOT NULL
    OR public.platform_allowed(o.platform_entity_id,o.environment,'platform:refund:execute') IS NOT TRUE
    THEN RAISE EXCEPTION 'Current refund recovery grant required' USING ERRCODE='42501'; END IF;
  UPDATE public.worker_tasks SET status='PENDING',next_attempt_at=clock_timestamp(),last_error_code=NULL WHERE id=t.id;
  INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'PLATFORM',o.platform_entity_id,o.platform_entity_id,o.environment,o.refund_id,'REFUND_RECOVERY_REQUESTED','SUCCESS','SERVICE',t.service_id,current_setting('app.correlation_id',true));
  RETURN true;
END $$;
CREATE OR REPLACE FUNCTION payment_task_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF current_user IN ('app_user','app_worker') AND(NEW.task_type IN ('PAYMENT_EXECUTE','REFUND_EXECUTE') OR(TG_OP='UPDATE' AND OLD.task_type IN ('PAYMENT_EXECUTE','REFUND_EXECUTE')))
    THEN RAISE EXCEPTION 'Use fenced execution commands' USING ERRCODE='42501'; END IF;
  RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION execution_worker(uuid,uuid,bigint,text,text),provider_transition(text,boolean,text,text,text,text,text),payment_prepare_sale(uuid,uuid,bigint),
  refund_execution_immutable(),refund_worker(uuid,uuid,bigint),refund_dispatch_authorized(uuid),refund_execute(uuid,timestamptz,integer),refund_final_result(uuid,text,text),
  refund_prepare(uuid,uuid,bigint),refund_record_result(uuid,uuid,bigint,bigint,text,text,text),refund_apply_result(uuid),refund_post(uuid,uuid,bigint),refund_posting_failed(uuid,uuid,bigint),
  refund_ack(uuid,uuid,bigint),refund_heartbeat(uuid,uuid,bigint),refund_resume(uuid) FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION payment_prepare(uuid,uuid,bigint),refund_execute(uuid,timestamptz,integer),refund_prepare(uuid,uuid,bigint),
  refund_record_result(uuid,uuid,bigint,bigint,text,text,text),refund_post(uuid,uuid,bigint),refund_posting_failed(uuid,uuid,bigint),
  refund_ack(uuid,uuid,bigint),refund_heartbeat(uuid,uuid,bigint),refund_resume(uuid) TO app_user;

-- Reauthorize the current domain grant and exact account in the short secret-read transaction.
CREATE FUNCTION provider_execute_authorize(account uuid,operation text) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE g public.service_grants;root public.provider_accounts;permission text;
BEGIN
  permission:=CASE operation WHEN 'SALE' THEN 'platform:payment:execute' WHEN 'REFUND' THEN 'platform:refund:execute' ELSE NULL END;
  SELECT * INTO g FROM public.service_grants WHERE id=NULLIF(current_setting('app.service_grant_id',true),'')::uuid FOR SHARE;
  IF NOT FOUND OR permission IS NULL OR current_setting('app.actor_kind',true) IS DISTINCT FROM 'SERVICE'
    OR g.revoked_at IS NOT NULL OR g.expires_at<=clock_timestamp()
    THEN RAISE EXCEPTION 'Current provider execution grant required' USING ERRCODE='42501'; END IF;
  SELECT * INTO root FROM public.provider_accounts WHERE id=account;
  IF NOT FOUND OR public.platform_allowed(root.platform_entity_id,root.environment,permission) IS NOT TRUE
    OR public.platform_allowed(root.platform_entity_id,root.environment,'platform:provider_secret:execute') IS NOT TRUE
    THEN RAISE EXCEPTION 'Provider account execution denied' USING ERRCODE='42501'; END IF;
END $$;
REVOKE ALL ON FUNCTION provider_execute_authorize(uuid,text) FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION provider_execute_authorize(uuid,text) TO app_user;

CREATE OR REPLACE FUNCTION refund_evidence_immutable() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
  IF OLD.event_type IN ('REFUND_REQUESTED','REFUND_APPROVED','REFUND_REQUEST_CANCELLED','REFUND_ACCOUNTING_RESULT','REFUND_PROVIDER_RESULT','REFUND_EXECUTION_SCHEDULED')
    OR EXISTS(SELECT 1 FROM public.refund_requests q WHERE q.request_event_id=OLD.id OR q.reservation_request_event_id=OLD.id)
    THEN RAISE EXCEPTION 'Immutable refund evidence' USING ERRCODE='23514'; END IF;
  IF TG_OP='DELETE' THEN RETURN OLD; END IF;
  RETURN NEW;
END $$;
-- The approved target is transitively bound to the immutable original capture and PSP reference.
CREATE FUNCTION refund_request_source() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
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
      AND request.actor_kind='USER' AND request.actor_id=NEW.requested_by AND request.event_type='REFUND_REQUESTED' AND request.aggregate_id=r.id
      AND reservation.scope_kind='ORGANIZATION' AND reservation.organization_id=r.organization_id AND reservation.environment=r.environment
      AND reservation.actor_kind='USER' AND reservation.actor_id=NEW.requested_by AND reservation.event_type='LEDGER_RESERVATION_REQUESTED'
      AND reservation.aggregate_type='PAYMENT' AND reservation.aggregate_id=r.payment_id)
    THEN RAISE EXCEPTION 'Refund request source/evidence mismatch' USING ERRCODE='23514'; END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER refund_request_source BEFORE INSERT ON refund_requests FOR EACH ROW EXECUTE FUNCTION refund_request_source();
REVOKE ALL ON FUNCTION refund_request_source() FROM PUBLIC,app_user,app_worker;