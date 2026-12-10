-- Preserve the execution duration beside accepted, fenced results. Earlier observations
-- have no measured duration and are outside the reporting sample.
CREATE TABLE provider_execution_measurements (
  observation_id uuid PRIMARY KEY,
  organization_id uuid NOT NULL REFERENCES organizations(id),
  environment varchar(8) NOT NULL CHECK(environment='SANDBOX'),
  provider_account_id uuid NOT NULL REFERENCES provider_accounts(id),
  attempt_id uuid NOT NULL,
  adapter_key varchar(80) NOT NULL,
  operation_kind varchar(8) NOT NULL CHECK(operation_kind IN ('SALE','REFUND')),
  dispatch_action varchar(8) NOT NULL CHECK(dispatch_action IN ('SUBMIT','QUERY')),
  outcome varchar(32) NOT NULL,
  elapsed_ms bigint NOT NULL CHECK(elapsed_ms>=0),
  observed_at timestamptz NOT NULL
);
CREATE INDEX ix_provider_measurement_tenant_time
  ON provider_execution_measurements(organization_id,environment,observed_at);
ALTER TABLE provider_execution_measurements ENABLE ROW LEVEL SECURITY;
ALTER TABLE provider_execution_measurements FORCE ROW LEVEL SECURITY;
CREATE POLICY provider_measurement_read ON provider_execution_measurements FOR SELECT USING (
  tenant_allowed(organization_id,environment,'org:routing:read'));
REVOKE ALL ON TABLE provider_execution_measurements FROM PUBLIC,app_user,app_worker;
GRANT SELECT ON provider_execution_measurements TO app_user;

CREATE FUNCTION payment_record_result(task uuid,token uuid,claim_fence bigint,expected_version bigint,
  result_outcome text,remote_ref text,error_code text,hosted_url text,expected_attempt uuid,elapsed_ms bigint)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE recorded boolean;
BEGIN
  IF elapsed_ms IS NULL OR elapsed_ms<0 THEN
    RAISE EXCEPTION 'Invalid provider duration' USING ERRCODE='22023';
  END IF;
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

CREATE FUNCTION refund_record_result(task uuid,token uuid,claim_fence bigint,expected_version bigint,
  result_outcome text,remote_ref text,error_code text,expected_attempt uuid,elapsed_ms bigint)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE recorded boolean;
BEGIN
  IF elapsed_ms IS NULL OR elapsed_ms<0 THEN
    RAISE EXCEPTION 'Invalid provider duration' USING ERRCODE='22023';
  END IF;
  recorded:=public.refund_record_result(task,token,claim_fence,expected_version,result_outcome,remote_ref,error_code);
  IF recorded THEN
    INSERT INTO public.provider_execution_measurements(observation_id,organization_id,environment,provider_account_id,
      attempt_id,adapter_key,operation_kind,dispatch_action,outcome,elapsed_ms,observed_at)
      SELECT e.id,a.organization_id,a.environment,a.provider_account_id,a.id,o.adapter_key,'REFUND',
        e.source_action,e.outcome,elapsed_ms,e.created_at
      FROM public.refund_provider_attempts a JOIN public.refund_operations o ON o.id=a.operation_id
      JOIN public.refund_provider_observations e ON e.attempt_id=a.id
      WHERE a.id=expected_attempt AND a.environment='SANDBOX' AND e.task_id=task
        AND e.fence=claim_fence AND e.attempt_version=expected_version AND e.accepted;
  END IF;
  RETURN recorded;
END $$;

REVOKE ALL ON FUNCTION payment_record_result(uuid,uuid,bigint,bigint,text,text,text,text,uuid,bigint),
  refund_record_result(uuid,uuid,bigint,bigint,text,text,text,uuid,bigint) FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION payment_record_result(uuid,uuid,bigint,bigint,text,text,text,text,uuid,bigint),
  refund_record_result(uuid,uuid,bigint,bigint,text,text,text,uuid,bigint) TO app_user;
