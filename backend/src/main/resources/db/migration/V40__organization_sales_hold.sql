-- A Sandbox sales stop is scoped to the platform and merchant pair.
CREATE TABLE organization_sales_holds (
  organization_id uuid NOT NULL REFERENCES organizations(id),
  platform_entity_id uuid NOT NULL REFERENCES platform_entities(id),
  environment varchar(8) NOT NULL CHECK(environment='SANDBOX'),
  held boolean NOT NULL,
  PRIMARY KEY(organization_id,platform_entity_id,environment)
);
REVOKE ALL ON TABLE organization_sales_holds FROM PUBLIC,app_user,app_worker;

CREATE FUNCTION organization_sales_is_held(org uuid,entity uuid,env text) RETURNS boolean
LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$
BEGIN
  IF env<>'SANDBOX' THEN RETURN false; END IF;
  PERFORM pg_advisory_xact_lock_shared(hashtextextended(org::text||'/'||entity::text||'/'||env,40));
  RETURN EXISTS(SELECT 1 FROM public.organization_sales_holds h
    WHERE h.organization_id=org AND h.platform_entity_id=entity AND h.environment=env AND h.held);
END $$;

CREATE FUNCTION check_sale_hold_on_admission() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
  IF public.organization_sales_is_held(NEW.organization_id,NEW.platform_entity_id,NEW.environment) THEN
    RAISE EXCEPTION 'Organization sales are on operational hold' USING ERRCODE='55000';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER check_sale_hold_on_admission BEFORE INSERT ON payment_operations
  FOR EACH ROW EXECUTE FUNCTION check_sale_hold_on_admission();

CREATE FUNCTION set_organization_sales_hold(org uuid,stop_sales boolean) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=NULLIF(current_setting('app.platform_entity_id',true),'')::uuid;
  signed_in timestamptz:=NULLIF(current_setting('app.authenticated_at',true),'')::timestamptz;
BEGIN
  IF org IS NULL OR stop_sales IS NULL OR current_setting('app.actor_kind',true) IS DISTINCT FROM 'USER'
    OR public.platform_allowed(entity,'SANDBOX','platform:provider_account:manage') IS NOT TRUE
    OR signed_in IS NULL OR signed_in>clock_timestamp() OR signed_in<=clock_timestamp()-interval '10 minutes'
    OR NOT EXISTS(SELECT 1 FROM public.merchant_provider_accounts b
      WHERE b.organization_id=org AND b.platform_entity_id=entity AND b.environment='SANDBOX') THEN
    RAISE EXCEPTION 'Recent scoped platform operator sign-in required' USING ERRCODE='42501';
  END IF;
  PERFORM pg_advisory_xact_lock(hashtextextended(org::text||'/'||entity::text||'/SANDBOX',40));
  INSERT INTO public.organization_sales_holds AS h VALUES(org,entity,'SANDBOX',stop_sales)
  ON CONFLICT(organization_id,platform_entity_id,environment) DO UPDATE SET held=excluded.held
    WHERE h.held IS DISTINCT FROM excluded.held;
  IF NOT FOUND THEN RETURN stop_sales; END IF;
  INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,subject_organization_id,environment,subject_id,
    action,result,actor_kind,actor_id,correlation_id,reason_code)
    VALUES(gen_random_uuid(),'PLATFORM',entity,entity,org,'SANDBOX',org,'ORGANIZATION_SALES_CONTROL',
      CASE WHEN stop_sales THEN 'HELD' ELSE 'RELEASED' END,'USER',public.execution_user(),
      current_setting('app.correlation_id',true),'OPERATIONAL_CONTROL');
  INSERT INTO public.audit_log(id,scope_kind,scope_id,organization_id,environment,subject_id,
    action,result,actor_kind,actor_id,correlation_id,reason_code)
    VALUES(gen_random_uuid(),'ORGANIZATION',org,org,'SANDBOX',org,'ORGANIZATION_SALES_CONTROL',
      CASE WHEN stop_sales THEN 'HELD' ELSE 'RELEASED' END,'USER',public.execution_user(),
      current_setting('app.correlation_id',true),'OPERATIONAL_CONTROL');
  RETURN stop_sales;
END $$;
REVOKE ALL ON FUNCTION organization_sales_is_held(uuid,uuid,text),check_sale_hold_on_admission(),
  set_organization_sales_hold(uuid,boolean) FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION set_organization_sales_hold(uuid,boolean) TO app_user;

CREATE FUNCTION get_organization_sales_hold(org uuid) RETURNS boolean
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=NULLIF(current_setting('app.platform_entity_id',true),'')::uuid;
BEGIN
  IF current_setting('app.actor_kind',true) IS DISTINCT FROM 'USER'
    OR public.platform_allowed(entity,'SANDBOX','platform:provider_account:manage') IS NOT TRUE
    OR NOT EXISTS(SELECT 1 FROM public.merchant_provider_accounts b
      WHERE b.organization_id=org AND b.platform_entity_id=entity AND b.environment='SANDBOX') THEN
    RAISE EXCEPTION 'Scoped platform operator required' USING ERRCODE='42501';
  END IF;
  RETURN EXISTS(SELECT 1 FROM public.organization_sales_holds h
    WHERE h.organization_id=org AND h.platform_entity_id=entity AND h.environment='SANDBOX' AND h.held);
END $$;
REVOKE ALL ON FUNCTION get_organization_sales_hold(uuid) FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION get_organization_sales_hold(uuid) TO app_user;

-- Only SUBMIT is affected. Queries continue to use the already dispatched account and key.
CREATE OR REPLACE FUNCTION payment_prepare_sale(task uuid,token uuid,claim_fence bigint) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE t public.worker_tasks; o public.payment_operations; a public.provider_attempts; action text; eligible boolean; held boolean; circuit_retry_at timestamptz;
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
      held:=public.organization_sales_is_held(o.organization_id,o.platform_entity_id,o.environment);
      IF o.business_deadline<=clock_timestamp() OR eligible IS NOT TRUE OR held OR a.submission_count>=5 THEN
        UPDATE public.payment_operations SET state=CASE WHEN a.submission_count>=5 THEN 'FAILED' ELSE 'CANCELLED' END,version=version+1,
          last_error_code=CASE WHEN a.submission_count>=5 THEN 'SUBMISSION_RETRY_EXHAUSTED' WHEN held THEN 'ORGANIZATION_SALES_HELD' ELSE 'SUBMISSION_CLOSED' END,updated_at=clock_timestamp() WHERE id=o.id;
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
