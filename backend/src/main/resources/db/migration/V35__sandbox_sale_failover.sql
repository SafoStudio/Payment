-- SANDBOX SALE failover keeps the original route and evidence while moving the current
-- payment/account pair together before any subsequent dispatch.
DO $$
DECLARE constraint_name text;
BEGIN
  SELECT conname INTO STRICT constraint_name FROM pg_constraint
    WHERE conrelid='provider_attempts'::regclass AND confrelid='payment_operations'::regclass AND contype='f';
  EXECUTE format('ALTER TABLE provider_attempts DROP CONSTRAINT %I',constraint_name);
  SELECT conname INTO STRICT constraint_name FROM pg_constraint
    WHERE conrelid='payment_operations'::regclass AND confrelid='payments'::regclass AND contype='f';
  EXECUTE format('ALTER TABLE payment_operations DROP CONSTRAINT %I',constraint_name);
END $$;

ALTER TABLE payment_operations
  ADD UNIQUE(organization_id,environment,id,platform_entity_id),
  ADD CONSTRAINT payment_operation_current_route_fk
    FOREIGN KEY(organization_id,environment,payment_id,merchant_provider_account_id,platform_entity_id,provider_account_id,currency)
    REFERENCES payments(organization_id,environment,id,merchant_provider_account_id,platform_entity_id,provider_account_id,currency)
    ON UPDATE CASCADE;

ALTER TABLE provider_attempts
  DROP CONSTRAINT provider_attempts_operation_id_key,
  ADD COLUMN attempt_number smallint NOT NULL DEFAULT 1 CHECK(attempt_number IN (1,2)),
  ADD UNIQUE(operation_id,attempt_number),
  ADD UNIQUE(operation_id,provider_account_id),
  ADD FOREIGN KEY(organization_id,environment,operation_id,platform_entity_id)
    REFERENCES payment_operations(organization_id,environment,id,platform_entity_id),
  ADD FOREIGN KEY(platform_entity_id,environment,provider_account_id)
    REFERENCES provider_accounts(platform_entity_id,environment,id);
CREATE UNIQUE INDEX ix_one_successful_sale_attempt ON provider_attempts(operation_id) WHERE state='SUCCEEDED';

CREATE FUNCTION sandbox_failover_adapter(adapter text) RETURNS boolean
LANGUAGE sql IMMUTABLE STRICT AS $$
  SELECT adapter IN ('atlas-card-mock','river-bank-mock','orbit-wallet-mock','summit-pay-mock')
$$;

CREATE FUNCTION snapshot_sale_fallback() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE fallback jsonb;
BEGIN
  IF NEW.environment='SANDBOX' AND NEW.routing_snapshot->>'selection'='PRIORITY_RULE'
    AND public.sandbox_failover_adapter(NEW.routing_snapshot->>'adapter') THEN
    SELECT jsonb_strip_nulls(jsonb_build_object('selection','PRIORITY_RULE','ruleId',r.id,'ruleVersion',r.version,
      'priority',r.priority,'bindingId',b.id,'bindingVersion',b.version,'accountId',b.provider_account_id,
      'adapter',sale.adapter_key,'externalMerchantRef',b.external_merchant_ref,
      'externalAccountHolderRef',b.external_account_holder_ref,'externalBalanceRef',b.external_balance_ref))
    INTO fallback
    FROM public.routing_rules r
    JOIN public.merchant_provider_accounts b ON b.id=r.merchant_provider_account_id
    CROSS JOIN LATERAL public.provider_binding_eligibility(b.id,'SALE',NEW.method,NEW.currency,NEW.amount) sale
    JOIN public.provider_accounts p ON p.id=b.provider_account_id
    JOIN public.providers adapter ON adapter.id=p.provider_id
    JOIN public.merchant_provider_capabilities bc ON bc.merchant_provider_account_id=b.id AND bc.method=NEW.method AND bc.currency=NEW.currency
    JOIN public.provider_account_capabilities pc ON pc.provider_account_id=p.id AND pc.method=NEW.method AND pc.currency=NEW.currency
    WHERE r.organization_id=NEW.organization_id AND r.environment=NEW.environment AND r.method=NEW.method
      AND r.currency=NEW.currency AND r.enabled AND b.platform_entity_id=NEW.platform_entity_id
      AND b.provider_account_id<>NEW.provider_account_id AND sale.eligible
      AND b.status_enabled AND p.status_enabled AND bc.status_enabled AND pc.status_enabled
      AND adapter.sandbox_only AND public.sandbox_failover_adapter(sale.adapter_key)
    ORDER BY r.priority,r.id LIMIT 1 FOR SHARE OF r,b;
    IF fallback IS NOT NULL THEN
      NEW.routing_snapshot:=NEW.routing_snapshot||jsonb_build_object('fallback',fallback);
    END IF;
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER snapshot_sale_fallback BEFORE INSERT ON payment_operations
  FOR EACH ROW EXECUTE FUNCTION snapshot_sale_fallback();

-- Both route guards require the stored second attempt and accepted proof for the first key.
CREATE FUNCTION sale_route_switch_allowed(operation uuid,old_binding uuid,old_account uuid,new_binding uuid,new_account uuid)
RETURNS boolean LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT EXISTS(
    SELECT 1 FROM public.payment_operations o
    JOIN public.provider_attempts a ON a.operation_id=o.id AND a.attempt_number=1
    JOIN public.provider_attempt_observations proof ON proof.attempt_id=a.id AND proof.attempt_version=a.version-1
      AND proof.task_id=a.dispatch_task_id AND proof.fence=a.dispatch_fence
    JOIN public.provider_attempts b ON b.operation_id=o.id AND b.attempt_number=2
    WHERE o.id=operation AND o.environment='SANDBOX' AND o.state IN ('CREATED','PENDING','UNKNOWN')
      AND (o.routing_snapshot->>'bindingId')::uuid=old_binding AND a.provider_account_id=old_account
      AND (o.routing_snapshot->'fallback'->>'bindingId')::uuid=new_binding
      AND (o.routing_snapshot->'fallback'->>'accountId')::uuid=new_account AND b.provider_account_id=new_account
      AND a.state='REJECTED' AND a.dispatch_action='QUERY' AND NOT a.provider_known AND a.provider_reference IS NULL
      AND proof.accepted AND proof.outcome='NOT_EXECUTED' AND proof.error_code='MOCK_KEY_FENCED'
      AND b.state='READY' AND b.submission_count=0)
$$;

CREATE FUNCTION immutable_sale_provider() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE operation uuid;
BEGIN
  IF (NEW.organization_id,NEW.environment,NEW.platform_entity_id,NEW.currency)
    IS DISTINCT FROM (OLD.organization_id,OLD.environment,OLD.platform_entity_id,OLD.currency) THEN
    RAISE EXCEPTION 'Immutable operation provider scope' USING ERRCODE='23514';
  END IF;
  IF (NEW.merchant_provider_account_id,NEW.provider_account_id)
    IS DISTINCT FROM (OLD.merchant_provider_account_id,OLD.provider_account_id) THEN
    SELECT o.id INTO operation FROM public.payment_operations o WHERE o.payment_id=OLD.id;
    IF OLD.status NOT IN ('CREATED','PENDING','UNKNOWN') OR public.sale_route_switch_allowed(operation,
      OLD.merchant_provider_account_id,OLD.provider_account_id,NEW.merchant_provider_account_id,NEW.provider_account_id) IS NOT TRUE THEN
      RAISE EXCEPTION 'Immutable operation provider' USING ERRCODE='23514';
    END IF;
  END IF;
  RETURN NEW;
END $$;

DROP TRIGGER payment_provider_immutable ON payments;
CREATE TRIGGER payment_provider_immutable BEFORE UPDATE ON payments
  FOR EACH ROW EXECUTE FUNCTION immutable_sale_provider();

CREATE FUNCTION switch_sale_to_fallback(o public.payment_operations,a public.provider_attempts,t public.worker_tasks)
RETURNS boolean LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$
DECLARE snapshot jsonb:=o.routing_snapshot->'fallback'; candidate public.merchant_provider_accounts;
BEGIN
  IF o.environment<>'SANDBOX' OR snapshot IS NULL OR a.attempt_number<>1 OR o.review_required
    OR o.business_deadline<=clock_timestamp()
    OR public.platform_allowed(o.platform_entity_id,o.environment,'platform:provider_secret:execute') IS NOT TRUE
    OR public.platform_allowed(o.platform_entity_id,o.environment,'platform:ledger:post') IS NOT TRUE THEN
    RETURN false;
  END IF;
  -- The rule is frozen at creation. Current account/binding eligibility can still block dispatch.
  SELECT b.* INTO candidate
    FROM public.merchant_provider_accounts b
    JOIN public.provider_accounts p ON p.id=b.provider_account_id
    JOIN public.providers adapter ON adapter.id=p.provider_id
    JOIN public.organizations z ON z.id=b.organization_id
    JOIN public.merchant_provider_capabilities bc ON bc.merchant_provider_account_id=b.id AND bc.method=o.method AND bc.currency=o.currency
    JOIN public.provider_account_capabilities pc ON pc.provider_account_id=p.id AND pc.method=o.method AND pc.currency=o.currency
    WHERE b.id=(snapshot->>'bindingId')::uuid AND b.version=(snapshot->>'bindingVersion')::bigint
      AND b.provider_account_id=(snapshot->>'accountId')::uuid AND b.provider_account_id<>a.provider_account_id
      AND (b.organization_id,b.environment,b.platform_entity_id)=(o.organization_id,o.environment,o.platform_entity_id)
      AND z.status='ACTIVE' AND adapter.sandbox_only AND adapter.adapter_key=snapshot->>'adapter'
      AND public.sandbox_failover_adapter(adapter.adapter_key)
      AND b.verification_status='VERIFIED' AND p.status='ACTIVE' AND b.sales_enabled AND p.sales_enabled
      AND bc.sales_enabled AND pc.sales_enabled AND o.amount BETWEEN pc.min_amount AND pc.max_amount
      AND b.status_enabled AND p.status_enabled AND bc.status_enabled AND pc.status_enabled
    FOR SHARE OF b,p,z,bc,pc;
  IF NOT FOUND OR o.business_deadline<=clock_timestamp() THEN RETURN false; END IF;

  INSERT INTO public.provider_attempts(id,organization_id,environment,operation_id,platform_entity_id,provider_account_id,
    provider_operation_id,adapter_key,sanitized_request,attempt_number)
    VALUES(gen_random_uuid(),o.organization_id,o.environment,o.id,o.platform_entity_id,candidate.provider_account_id,
      gen_random_uuid(),snapshot->>'adapter',a.sanitized_request,2);
  UPDATE public.payments SET merchant_provider_account_id=candidate.id,provider_account_id=candidate.provider_account_id
    WHERE id=o.payment_id;
  INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'PLATFORM',t.platform_entity_id,t.platform_entity_id,t.environment,o.payment_id,
      'PAYMENT_SALE_FAILOVER','MOCK_KEY_FENCED','SERVICE',t.service_id,t.correlation_id);
  RETURN true;
END $$;

REVOKE ALL ON FUNCTION sandbox_failover_adapter(text),snapshot_sale_fallback(),sale_route_switch_allowed(uuid,uuid,uuid,uuid,uuid),
  immutable_sale_provider(),switch_sale_to_fallback(payment_operations,provider_attempts,worker_tasks)
  FROM PUBLIC,app_user,app_worker;

CREATE OR REPLACE FUNCTION payment_execution_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP='DELETE' THEN RAISE EXCEPTION 'Immutable payment execution record' USING ERRCODE='23514'; END IF;
  IF TG_TABLE_NAME='payment_operations' AND
    (to_jsonb(NEW)-ARRAY['merchant_provider_account_id','provider_account_id','state','accounting_status','capture_event_id','capture_journal_id','review_required','last_error_code','version','updated_at'])
    IS DISTINCT FROM (to_jsonb(OLD)-ARRAY['merchant_provider_account_id','provider_account_id','state','accounting_status','capture_event_id','capture_journal_id','review_required','last_error_code','version','updated_at'])
    THEN RAISE EXCEPTION 'Immutable payment operation identity' USING ERRCODE='23514'; END IF;
  IF TG_TABLE_NAME='payment_operations' THEN
    IF (NEW.merchant_provider_account_id,NEW.provider_account_id)
      IS DISTINCT FROM (OLD.merchant_provider_account_id,OLD.provider_account_id)
      AND public.sale_route_switch_allowed(OLD.id,OLD.merchant_provider_account_id,OLD.provider_account_id,
        NEW.merchant_provider_account_id,NEW.provider_account_id) IS NOT TRUE THEN
      RAISE EXCEPTION 'Immutable payment operation provider' USING ERRCODE='23514';
    END IF;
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

CREATE OR REPLACE FUNCTION payment_prepare_sale(task uuid,token uuid,claim_fence bigint) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE t public.worker_tasks; o public.payment_operations; a public.provider_attempts; action text; eligible boolean; circuit_retry_at timestamptz;
BEGIN
  t:=public.payment_worker(task,token,claim_fence);
  SELECT * INTO STRICT o FROM public.payment_operations WHERE id=t.aggregate_id AND platform_entity_id=t.platform_entity_id AND environment=t.environment FOR UPDATE;
  SELECT * INTO STRICT a FROM public.provider_attempts
    WHERE operation_id=o.id AND provider_account_id=o.provider_account_id FOR UPDATE;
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
        WHERE b.id=o.merchant_provider_account_id
          AND (a.attempt_number=1 OR
            (b.version=(o.routing_snapshot->'fallback'->>'bindingVersion')::bigint
              AND b.status_enabled AND r.status_enabled AND bc.status_enabled AND rc.status_enabled));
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
        IF o.environment='SANDBOX' THEN
          circuit_retry_at:=public.provider_circuit_retry_at(a.provider_account_id,t.id,t.fence);
        END IF;
        IF circuit_retry_at IS NULL THEN
          UPDATE public.provider_attempts SET state='IN_FLIGHT',submission_count=submission_count+1,
            first_dispatched_at=COALESCE(first_dispatched_at,clock_timestamp()) WHERE id=a.id;
        ELSE
          action:='WAIT';
          PERFORM public.defer_provider_circuit_task(t.id,circuit_retry_at,o.business_deadline);
        END IF;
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

CREATE OR REPLACE FUNCTION payment_prepare(task uuid,token uuid,claim_fence bigint) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE plan jsonb; metadata jsonb;
BEGIN
  plan:=public.payment_prepare_sale(task,token,claim_fence);
  SELECT CASE a.attempt_number WHEN 2 THEN o.routing_snapshot->'fallback' ELSE o.routing_snapshot END INTO metadata
    FROM public.payment_operations o JOIN public.provider_attempts a ON a.operation_id=o.id
    WHERE o.id=(plan->>'operationId')::uuid AND a.id=(plan->>'attemptId')::uuid;
  RETURN plan||jsonb_build_object('operationKind','SALE','originalPaymentReference',NULL,'bindingMetadata',
    jsonb_strip_nulls(jsonb_build_object('bindingId',metadata->>'bindingId','externalMerchantRef',metadata->>'externalMerchantRef',
      'externalAccountHolderRef',metadata->>'externalAccountHolderRef','externalBalanceRef',metadata->>'externalBalanceRef')));
END $$;

CREATE OR REPLACE FUNCTION payment_record_result(task uuid,token uuid,claim_fence bigint,expected_version bigint,
  result_outcome text,remote_ref text,error_code text) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE t public.worker_tasks; o public.payment_operations; a public.provider_attempts; target text; conflict boolean:=false; evidence uuid; transition jsonb; fenced_out boolean; switched boolean:=false;
BEGIN
  t:=public.payment_worker(task,token,claim_fence);
  -- Refund admission locks the payment before its execution facts.
  PERFORM 1 FROM public.payments p JOIN public.payment_operations op ON op.payment_id=p.id
    WHERE op.id=t.aggregate_id FOR UPDATE OF p;
  SELECT * INTO STRICT o FROM public.payment_operations WHERE id=t.aggregate_id AND platform_entity_id=t.platform_entity_id AND environment=t.environment FOR UPDATE;
  SELECT * INTO STRICT a FROM public.provider_attempts
    WHERE operation_id=o.id AND provider_account_id=o.provider_account_id FOR UPDATE;
  PERFORM public.payment_worker(task,token,claim_fence);
  IF a.version<>expected_version OR a.dispatch_task_id IS DISTINCT FROM task OR a.dispatch_fence IS DISTINCT FROM claim_fence THEN RETURN false; END IF;
  transition:=public.provider_transition(a.state,a.provider_known,a.provider_reference,a.dispatch_action,result_outcome,remote_ref,error_code);
  target:=transition->>'state'; conflict:=NOT(transition->>'accepted')::boolean;
  fenced_out:=NOT conflict AND o.environment='SANDBOX' AND a.dispatch_action='QUERY'
    AND a.provider_reference IS NULL AND public.sandbox_failover_adapter(a.adapter_key)
    AND result_outcome='NOT_EXECUTED' AND error_code='MOCK_KEY_FENCED';
  INSERT INTO public.provider_attempt_observations(id,attempt_id,task_id,fence,attempt_version,outcome,provider_reference,error_code,accepted)
    VALUES(gen_random_uuid(),a.id,t.id,t.fence,a.version,result_outcome,remote_ref,error_code,NOT conflict);
  IF conflict THEN
    UPDATE public.payment_operations SET review_required=true,last_error_code='CONFLICTING_PROVIDER_EVIDENCE',version=version+1,updated_at=clock_timestamp() WHERE id=o.id;
    UPDATE public.worker_tasks SET status='DEAD',last_error_code='CONFLICTING_PROVIDER_EVIDENCE',lease_token=NULL,lease_until=NULL WHERE id=t.id;
  ELSE
    UPDATE public.provider_attempts SET state=CASE WHEN fenced_out THEN 'REJECTED' ELSE target END,provider_reference=COALESCE(provider_reference,remote_ref),last_observed_at=clock_timestamp(),version=version+1,
      provider_known=provider_known OR remote_ref IS NOT NULL OR result_outcome IN ('CONFIRMED_SUCCESS','FINAL_DECLINE','PENDING','CUSTOMER_ACTION') WHERE id=a.id;
    IF fenced_out THEN
      switched:=public.switch_sale_to_fallback(o,a,t);
      IF NOT switched THEN target:='REJECTED'; END IF;
      PERFORM public.payment_worker(task,token,claim_fence);
    END IF;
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
      next_attempt_at=clock_timestamp()+CASE WHEN switched OR target IN ('SUCCEEDED','DECLINED','REJECTED') THEN interval '0 seconds'
        ELSE public.provider_retry_delay(t.attempts) END,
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

CREATE OR REPLACE FUNCTION merchant_payment_create(value numeric,ccy text,payment_method text,merchant_ref text,command_key text,binding uuid DEFAULT NULL) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE k public.merchant_api_keys; previous public.merchant_payment_commands; o public.payment_operations;
  b public.merchant_provider_accounts; policy public.merchant_execution_policies; g public.service_grants;
  selected uuid; rule_snapshot jsonb; pay uuid; request_hash text; fingerprint text; digits integer; deadline timestamptz; timeout_ms integer:=5000;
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
  IF FOUND THEN
    selected:=COALESCE(binding,(o.routing_snapshot->>'bindingId')::uuid,o.merchant_provider_account_id);
    deadline:=o.business_deadline;timeout_ms:=o.http_timeout_ms;
  ELSE
    selected:=binding;deadline:=clock_timestamp()+interval '24 hours';
    IF selected IS NULL THEN
      SELECT r.merchant_provider_account_id,
        jsonb_build_object('selection','PRIORITY_RULE','ruleId',r.id,'ruleVersion',r.version,'priority',r.priority)
      INTO selected,rule_snapshot
      FROM public.routing_rules r
        CROSS JOIN LATERAL public.provider_binding_eligibility(r.merchant_provider_account_id,'SALE',payment_method,ccy,value) eligible
        WHERE r.organization_id=k.organization_id AND r.environment=k.environment AND r.method=payment_method AND r.currency=ccy
          AND r.enabled AND eligible.eligible ORDER BY r.priority,r.id LIMIT 1 FOR SHARE OF r;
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
  pay:=public.payment_submit_with_route(selected,value,ccy,payment_method,merchant_ref,command_key,fingerprint,deadline,timeout_ms,g.id,rule_snapshot);
  INSERT INTO public.merchant_payment_commands VALUES(k.organization_id,k.environment,command_key,request_hash,pay);
  RETURN pay;
END $$;

CREATE OR REPLACE FUNCTION refund_execute(refund uuid,deadline timestamptz,timeout_ms integer) RETURNS uuid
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
      q.approval_id,source.id,q.original_provider_reference,source.method,source_attempt.adapter_key,
      CASE source_attempt.attempt_number WHEN 2 THEN source.routing_snapshot->'fallback' ELSE source.routing_snapshot END,deadline,timeout_ms);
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

CREATE OR REPLACE FUNCTION provider_event_route(receipt uuid) RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE g public.service_grants;e public.provider_event_inbox;t public.worker_tasks;target record;
  candidate_count integer;target_operation uuid;target_attempt uuid;reason text;transition jsonb;
BEGIN
  g:=public.provider_inbox_authorize('platform:provider_event:process');
  SELECT * INTO e FROM public.provider_event_inbox WHERE id=receipt
    AND platform_entity_id=g.platform_entity_id AND environment=g.environment FOR UPDATE;
  IF NOT FOUND THEN RAISE EXCEPTION 'Inbox receipt unavailable' USING ERRCODE='42501'; END IF;
  IF e.status IN ('ROUTED','QUARANTINED') OR e.next_attempt_at>clock_timestamp() THEN RETURN e.status; END IF;
  UPDATE public.provider_event_inbox SET processing_attempts=processing_attempts+1 WHERE id=e.id;
  SELECT count(*),(array_agg(x.operation_id))[1],(array_agg(x.attempt_id))[1] INTO candidate_count,target_operation,target_attempt
    FROM public.provider_inbox_targets x WHERE x.provider_account_id=e.provider_account_id
      AND x.platform_entity_id=e.platform_entity_id AND x.environment=e.environment AND x.operation=e.operation
      AND CASE WHEN e.provider_operation_id IS NOT NULL THEN x.provider_operation_id=e.provider_operation_id
        ELSE x.provider_reference=COALESCE(e.result_reference,e.object_reference) END;
  IF candidate_count=0 THEN RETURN public.provider_event_defer(e.id,'UNKNOWN_OPERATION'); END IF;
  IF candidate_count>1 THEN reason:='AMBIGUOUS_OPERATION';
  ELSE
    -- SKIP LOCKED avoids waiting on an active result transaction. A live/expired lease is left
    -- intact; only its owner or the existing reclaim mechanism may change that execution.
    SELECT * INTO t FROM public.worker_tasks WHERE aggregate_id=target_operation
      AND task_kind='SAGA' AND task_type=CASE e.operation WHEN 'SALE' THEN 'PAYMENT_EXECUTE' ELSE 'REFUND_EXECUTE' END
      AND scope_kind='PLATFORM' AND platform_entity_id=e.platform_entity_id AND environment=e.environment
      FOR UPDATE SKIP LOCKED;
    IF NOT FOUND OR t.status='LEASED' THEN RETURN public.provider_event_defer(e.id,'EXECUTION_BUSY'); END IF;
    IF e.operation='SALE' THEN
      PERFORM 1 FROM public.payment_operations WHERE id=target_operation FOR UPDATE;
      PERFORM 1 FROM public.provider_attempts WHERE provider_attempts.id=target_attempt FOR UPDATE;
    ELSE
      -- Preserve the execution worker's task -> book -> payment -> refund -> operation -> attempt order.
      PERFORM 1 FROM public.books b JOIN public.refund_operations o ON o.platform_entity_id=b.platform_entity_id
        AND o.environment=b.environment AND o.currency=b.currency WHERE o.id=target_operation FOR UPDATE OF b;
      PERFORM 1 FROM public.payments p JOIN public.refund_operations o ON o.payment_id=p.id WHERE o.id=target_operation FOR UPDATE OF p;
      PERFORM 1 FROM public.refunds r JOIN public.refund_operations o ON o.refund_id=r.id WHERE o.id=target_operation FOR UPDATE OF r;
      PERFORM 1 FROM public.refund_operations WHERE id=target_operation FOR UPDATE;
      PERFORM 1 FROM public.refund_provider_attempts WHERE refund_provider_attempts.operation_id=target_operation FOR UPDATE;
    END IF;
    SELECT * INTO STRICT target FROM public.provider_inbox_targets x WHERE x.attempt_id=target_attempt AND x.operation=e.operation;
    IF target.state<>'READY' THEN
      transition:=public.provider_transition(target.state,true,target.provider_reference,'QUERY',e.outcome,e.result_reference,e.diagnostic_code);
    END IF;
    reason:=CASE WHEN target.state='READY' THEN 'NOT_DISPATCHED'
      WHEN target.provider_reference IS NOT NULL AND e.result_reference IS NOT NULL AND target.provider_reference<>e.result_reference THEN 'REFERENCE_CONFLICT'
      WHEN NOT (transition->>'accepted')::boolean THEN 'CONFLICTING_FINAL_OUTCOME'
      WHEN t.status='DEAD' THEN 'EXECUTION_QUARANTINED' ELSE NULL END;
    IF reason IS NULL THEN
      IF target.state IN ('SUCCEEDED','DECLINED','REJECTED') OR t.status='DONE' THEN
        UPDATE public.provider_event_inbox SET status='ROUTED',routed_task_id=t.id,routing_result='ALREADY_FINAL',last_processing_code=NULL WHERE id=e.id;
      ELSE
        -- A verified hint prevents safe-resubmit even after a prior NOT_EXECUTED observation.
        -- It never supplies a capture/release/disbursement fact. The original query checks the
        -- original account, immutable source, live worker grant, capabilities and result fence.
        IF e.operation='SALE' THEN
          UPDATE public.provider_attempts SET state=CASE WHEN state IN ('IN_FLIGHT','RETRYABLE') THEN 'UNKNOWN' ELSE state END,
            provider_known=true,version=version+1 WHERE id=target.attempt_id;
        ELSE
          UPDATE public.refund_provider_attempts SET state=CASE WHEN state IN ('IN_FLIGHT','RETRYABLE') THEN 'UNKNOWN' ELSE state END,
            provider_known=true,version=version+1 WHERE id=target.attempt_id;
        END IF;
        UPDATE public.worker_tasks SET next_attempt_at=LEAST(next_attempt_at,clock_timestamp()) WHERE id=t.id;
        UPDATE public.provider_event_inbox SET status='ROUTED',routed_task_id=t.id,routing_result='QUERY_SCHEDULED',last_processing_code=NULL WHERE id=e.id;
      END IF;
    END IF;
  END IF;
  IF reason IS NOT NULL THEN
    UPDATE public.provider_event_inbox SET status='QUARANTINED',quarantine_reason=reason,last_processing_code=reason WHERE id=e.id;
    IF t.id IS NOT NULL AND t.status='PENDING' AND reason IN ('NOT_DISPATCHED','REFERENCE_CONFLICT','CONFLICTING_FINAL_OUTCOME') THEN
      -- Contradictory authenticated evidence freezes automatic execution. An explicit audited
      -- resume can query the same operation, but must never blindly submit its key again.
      IF target.state NOT IN ('SUCCEEDED','DECLINED','REJECTED') THEN
        IF e.operation='SALE' THEN
          UPDATE public.provider_attempts SET state=CASE WHEN state IN ('READY','RETRYABLE','IN_FLIGHT') THEN 'UNKNOWN' ELSE state END,
            provider_known=true,version=version+1 WHERE id=target.attempt_id;
        ELSE
          UPDATE public.refund_provider_attempts SET state=CASE WHEN state IN ('READY','RETRYABLE','IN_FLIGHT') THEN 'UNKNOWN' ELSE state END,
            provider_known=true,version=version+1 WHERE id=target.attempt_id;
        END IF;
      END IF;
      UPDATE public.worker_tasks SET status='DEAD',last_error_code='PROVIDER_EVENT_QUARANTINED',lease_token=NULL,lease_until=NULL WHERE id=t.id;
      IF e.operation='SALE' THEN
        UPDATE public.payment_operations SET review_required=true,last_error_code='PROVIDER_EVENT_QUARANTINED',version=version+1,updated_at=clock_timestamp() WHERE id=target_operation;
      ELSE
        UPDATE public.refund_operations SET review_required=true,last_error_code='PROVIDER_EVENT_QUARANTINED',version=version+1,updated_at=clock_timestamp() WHERE id=target_operation;
      END IF;
    END IF;
  END IF;
  -- Recheck wall-clock expiry after business locks, not just at statement start.
  PERFORM public.provider_inbox_authorize('platform:provider_event:process');
  INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    SELECT gen_random_uuid(),'PLATFORM',e.platform_entity_id,e.platform_entity_id,e.environment,e.id,'PROVIDER_EVENT_ROUTED',
      COALESCE(reason,routing_result),'SERVICE',g.service_id,current_setting('app.correlation_id',true)
      FROM public.provider_event_inbox WHERE id=e.id;
  RETURN CASE WHEN reason IS NULL THEN 'ROUTED' ELSE 'QUARANTINED' END;
END $$;

CREATE OR REPLACE VIEW treasury_local_operations AS
 SELECT a.provider_operation_id AS operation_id,p.id AS local_id,p.organization_id,p.platform_entity_id,p.environment,p.provider_account_id,
 'SALE'::text AS kind,p.amount,p.currency,a.provider_reference,a.state,
 CASE a.attempt_number WHEN 2 THEN COALESCE(a.first_dispatched_at,a.created_at) ELSE p.created_at END AS created_at,
 EXISTS(SELECT 1 FROM ledger_journals j WHERE j.payment_id=p.payment_id AND j.effect='CAPTURE') AS posted,p.payment_id AS source_payment_id
 FROM payment_operations p JOIN provider_attempts a ON a.operation_id=p.id AND a.provider_account_id=p.provider_account_id
 UNION ALL
 SELECT a.provider_operation_id,p.id,p.organization_id,p.platform_entity_id,p.environment,p.provider_account_id,'REFUND',p.amount,p.currency,a.provider_reference,a.state,p.created_at,
 EXISTS(SELECT 1 FROM ledger_reservations r WHERE r.id=p.approval_id AND r.state='CONSUMED'),p.payment_id
 FROM refund_operations p JOIN refund_provider_attempts a ON a.operation_id=p.id
 UNION ALL SELECT p.id,p.id,p.organization_id,p.platform_entity_id,p.environment,p.provider_account_id,'PAYOUT',p.amount,p.currency,p.provider_reference,p.state,p.created_at,p.posted,NULL::uuid FROM payout_requests p;
