-- Spread provider retries and status queries while keeping final outcomes immediately runnable.
CREATE FUNCTION provider_retry_delay(attempts integer) RETURNS interval
LANGUAGE sql VOLATILE STRICT SET search_path=pg_catalog,public AS $$
  SELECT make_interval(secs=>5*GREATEST(1,LEAST(attempts,59))+1+floor(random()*5)::integer)
$$;

REVOKE ALL ON FUNCTION provider_retry_delay(integer) FROM PUBLIC,app_user,app_worker;

CREATE OR REPLACE FUNCTION refund_record_result(task uuid,token uuid,claim_fence bigint,expected_version bigint,result_outcome text,remote_ref text,error_code text) RETURNS boolean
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
      next_attempt_at=clock_timestamp()+CASE WHEN target IN ('SUCCEEDED','DECLINED','REJECTED') THEN interval '0 seconds' ELSE public.provider_retry_delay(t.attempts) END,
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
