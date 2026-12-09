-- Gate new SANDBOX submissions. Recovery queries do not participate in the circuit.
CREATE TABLE provider_execution_circuits (
  provider_account_id uuid PRIMARY KEY REFERENCES provider_accounts(id) ON DELETE CASCADE,
  consecutive_failures integer NOT NULL DEFAULT 0 CHECK(consecutive_failures BETWEEN 0 AND 3),
  open_until timestamptz,
  probe_task_id uuid,
  probe_fence bigint,
  CHECK((open_until IS NOT NULL)=(consecutive_failures=3)),
  CHECK((probe_task_id IS NULL)=(probe_fence IS NULL)),
  CHECK(probe_task_id IS NULL OR open_until IS NOT NULL)
);
REVOKE ALL ON TABLE provider_execution_circuits FROM PUBLIC,app_user,app_worker;

-- NULL grants dispatch; otherwise return when the task can reconsider its submission.
CREATE FUNCTION provider_circuit_retry_at(account uuid,task uuid,claim_fence bigint) RETURNS timestamptz
LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$
DECLARE circuit public.provider_execution_circuits; active_until timestamptz;
BEGIN
  INSERT INTO public.provider_execution_circuits(provider_account_id) VALUES(account)
    ON CONFLICT DO NOTHING;
  SELECT * INTO STRICT circuit FROM public.provider_execution_circuits c
    WHERE c.provider_account_id=account FOR UPDATE;
  IF circuit.open_until IS NULL THEN RETURN NULL; END IF;
  IF circuit.open_until>clock_timestamp() THEN RETURN circuit.open_until; END IF;

  SELECT t.lease_until INTO active_until FROM public.worker_tasks t
    WHERE t.id=circuit.probe_task_id AND t.fence=circuit.probe_fence
      AND t.status='LEASED' AND t.lease_until>clock_timestamp();
  IF FOUND THEN RETURN LEAST(active_until,clock_timestamp()+interval '5 seconds'); END IF;

  UPDATE public.provider_execution_circuits SET probe_task_id=task,probe_fence=claim_fence
    WHERE provider_account_id=account;
  RETURN NULL;
END $$;

CREATE FUNCTION defer_provider_circuit_task(task uuid,retry_at timestamptz,deadline timestamptz) RETURNS void
LANGUAGE sql SET search_path=pg_catalog,public AS $$
  UPDATE public.worker_tasks SET status='PENDING',next_attempt_at=LEAST(retry_at,deadline),
    last_error_code='PROVIDER_CIRCUIT_OPEN',lease_token=NULL,lease_until=NULL
  WHERE id=task
$$;

CREATE FUNCTION observe_provider_circuit() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$
DECLARE account uuid; dispatched_action text; circuit public.provider_execution_circuits;
  failed boolean; responded boolean;
BEGIN
  IF NEW.accepted IS NOT TRUE THEN RETURN NEW; END IF;
  IF TG_TABLE_NAME='provider_attempt_observations' THEN
    SELECT a.provider_account_id,a.dispatch_action INTO account,dispatched_action
      FROM public.provider_attempts a WHERE a.id=NEW.attempt_id AND a.environment='SANDBOX';
  ELSE
    SELECT a.provider_account_id,NEW.source_action INTO account,dispatched_action
      FROM public.refund_provider_attempts a WHERE a.id=NEW.attempt_id AND a.environment='SANDBOX';
  END IF;
  IF account IS NULL OR dispatched_action IS DISTINCT FROM 'SUBMIT' THEN RETURN NEW; END IF;
  failed:=NEW.outcome IN ('UNKNOWN','TRANSIENT_FAILURE');
  responded:=NEW.outcome IN ('CONFIRMED_SUCCESS','FINAL_DECLINE','PENDING','CUSTOMER_ACTION');

  SELECT * INTO circuit FROM public.provider_execution_circuits c
    WHERE c.provider_account_id=account FOR UPDATE;
  IF NOT FOUND THEN RETURN NEW; END IF;
  IF circuit.open_until IS NOT NULL THEN
    IF circuit.probe_task_id IS DISTINCT FROM NEW.task_id OR circuit.probe_fence IS DISTINCT FROM NEW.fence THEN
      RETURN NEW;
    END IF;
    UPDATE public.provider_execution_circuits
      SET consecutive_failures=CASE WHEN responded THEN 0 ELSE 3 END,
        open_until=CASE WHEN responded THEN NULL ELSE clock_timestamp()+interval '30 seconds' END,
        probe_task_id=NULL,probe_fence=NULL
      WHERE provider_account_id=account;
  ELSIF failed THEN
    UPDATE public.provider_execution_circuits
      SET consecutive_failures=consecutive_failures+1,
        open_until=CASE WHEN consecutive_failures=2 THEN clock_timestamp()+interval '30 seconds' END
      WHERE provider_account_id=account;
  ELSIF responded AND circuit.consecutive_failures>0 THEN
    UPDATE public.provider_execution_circuits SET consecutive_failures=0 WHERE provider_account_id=account;
  END IF;
  RETURN NEW;
END $$;

REVOKE ALL ON FUNCTION provider_circuit_retry_at(uuid,uuid,bigint),
  defer_provider_circuit_task(uuid,timestamptz,timestamptz),observe_provider_circuit()
  FROM PUBLIC,app_user,app_worker;

CREATE TRIGGER observe_sale_provider_circuit AFTER INSERT ON provider_attempt_observations
  FOR EACH ROW EXECUTE FUNCTION observe_provider_circuit();
CREATE TRIGGER observe_refund_provider_circuit AFTER INSERT ON refund_provider_observations
  FOR EACH ROW EXECUTE FUNCTION observe_provider_circuit();

CREATE OR REPLACE FUNCTION payment_prepare_sale(task uuid,token uuid,claim_fence bigint) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE t public.worker_tasks; o public.payment_operations; a public.provider_attempts; action text; eligible boolean; circuit_retry_at timestamptz;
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

CREATE OR REPLACE FUNCTION refund_prepare(task uuid,token uuid,claim_fence bigint) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE t public.worker_tasks;o public.refund_operations;a public.refund_provider_attempts;r public.refunds;
  action text;enabled boolean;safe_failure text;totals record;metadata jsonb; circuit_retry_at timestamptz;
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
          IF o.environment='SANDBOX' THEN
            circuit_retry_at:=public.provider_circuit_retry_at(a.provider_account_id,t.id,t.fence);
          END IF;
          IF circuit_retry_at IS NULL THEN
            UPDATE public.refund_provider_attempts SET state='IN_FLIGHT',submission_count=submission_count+1,
              first_dispatched_at=COALESCE(first_dispatched_at,clock_timestamp()) WHERE id=a.id;
          ELSE action:='WAIT'; END IF;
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
    ELSIF circuit_retry_at IS NOT NULL THEN
      PERFORM public.defer_provider_circuit_task(t.id,circuit_retry_at,o.business_deadline);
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
