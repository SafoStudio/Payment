CREATE OR REPLACE FUNCTION public.payment_record_result(task uuid,token uuid,claim_fence bigint,expected_version bigint,
  result_outcome text,remote_ref text,error_code text,hosted_url text,expected_attempt uuid,elapsed_ms bigint)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE claimed public.worker_tasks; recorded boolean;
BEGIN
  claimed:=public.payment_worker(task,token,claim_fence);
  IF elapsed_ms IS NULL OR elapsed_ms<0 THEN
    RAISE EXCEPTION 'Invalid provider duration' USING ERRCODE='22023';
  END IF;
  -- The task lock held by payment_worker serializes dispatch and result recording.
  IF NOT EXISTS (
    SELECT 1 FROM public.payment_operations o
    JOIN public.provider_attempts a ON a.operation_id=o.id AND a.provider_account_id=o.provider_account_id
    WHERE o.id=claimed.aggregate_id AND a.id=expected_attempt AND a.version=expected_version
      AND a.dispatch_task_id=task AND a.dispatch_fence=claim_fence
  ) THEN RETURN false; END IF;
  recorded:=public.payment_record_result(task,token,claim_fence,expected_version,result_outcome,remote_ref,error_code,hosted_url);
  IF recorded THEN
    INSERT INTO public.provider_execution_measurements(observation_id,organization_id,environment,provider_account_id,
      attempt_id,adapter_key,operation_kind,dispatch_action,outcome,elapsed_ms,observed_at)
      SELECT e.id,a.organization_id,a.environment,a.provider_account_id,a.id,a.adapter_key,'SALE',
        a.dispatch_action,e.outcome,elapsed_ms,e.created_at
      FROM public.provider_attempts a JOIN public.provider_attempt_observations e ON e.attempt_id=a.id
      WHERE a.id=expected_attempt AND a.environment='SANDBOX' AND e.task_id=task
        AND e.fence=claim_fence AND e.attempt_version=expected_version AND e.accepted;
  END IF;
  RETURN recorded;
END $$;

-- Only the entry point that verifies the attempt identity is callable by the runtime role.
REVOKE EXECUTE ON FUNCTION public.payment_record_result(uuid,uuid,bigint,bigint,text,text,text),
  public.payment_record_result(uuid,uuid,bigint,bigint,text,text,text,text) FROM app_user;
