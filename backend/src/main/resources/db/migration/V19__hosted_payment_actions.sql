-- A hosted URL is a scoped instruction, never payment-success evidence.
CREATE TABLE payment_customer_actions (
  operation_id uuid NOT NULL,
  attempt_id uuid NOT NULL,
  attempt_version bigint NOT NULL,
  organization_id uuid NOT NULL,
  environment varchar(8) NOT NULL,
  action_url text NOT NULL CHECK(length(action_url)<=2048 AND action_url ~ '^https?://'),
  created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  PRIMARY KEY(attempt_id,attempt_version),
  FOREIGN KEY(organization_id,environment,operation_id) REFERENCES payment_operations(organization_id,environment,id),
  FOREIGN KEY(attempt_id,attempt_version) REFERENCES provider_attempt_observations(attempt_id,attempt_version)
);
CREATE INDEX ix_payment_customer_action ON payment_customer_actions(operation_id,created_at DESC);
CREATE FUNCTION payment_customer_action_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'Immutable hosted action instruction' USING ERRCODE='23514'; END $$;
CREATE TRIGGER payment_customer_action_immutable BEFORE UPDATE OR DELETE ON payment_customer_actions
  FOR EACH ROW EXECUTE FUNCTION payment_customer_action_immutable();
ALTER TABLE payment_customer_actions ENABLE ROW LEVEL SECURITY;
ALTER TABLE payment_customer_actions FORCE ROW LEVEL SECURITY;
CREATE POLICY payment_customer_action_read ON payment_customer_actions FOR SELECT USING (
  tenant_allowed(organization_id,environment,'org:payment:read') OR EXISTS(
    SELECT 1 FROM payment_operations o WHERE o.id=operation_id
      AND platform_allowed(o.platform_entity_id,o.environment,'platform:payment:execute')));
GRANT SELECT ON payment_customer_actions TO app_user;

CREATE FUNCTION payment_record_result(task uuid,token uuid,claim_fence bigint,expected_version bigint,
  result_outcome text,remote_ref text,error_code text,hosted_url text) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE recorded boolean;
BEGIN
  IF hosted_url IS NOT NULL AND (result_outcome IS DISTINCT FROM 'CUSTOMER_ACTION' OR length(hosted_url)>2048
      OR hosted_url !~ '^https?://[^/@[:space:]]+(:[0-9]+)?/' OR hosted_url ~ '[[:cntrl:]]') THEN
    RAISE EXCEPTION 'Invalid hosted action instruction' USING ERRCODE='22023'; END IF;
  recorded:=public.payment_record_result(task,token,claim_fence,expected_version,result_outcome,remote_ref,error_code);
  IF recorded AND hosted_url IS NOT NULL THEN
    INSERT INTO public.payment_customer_actions(operation_id,attempt_id,attempt_version,organization_id,environment,action_url)
      SELECT o.id,a.id,expected_version,o.organization_id,o.environment,hosted_url
      FROM public.worker_tasks t JOIN public.payment_operations o ON o.id=t.aggregate_id
        JOIN public.provider_attempts a ON a.operation_id=o.id
        JOIN public.provider_attempt_observations evidence ON evidence.attempt_id=a.id AND evidence.attempt_version=expected_version
      WHERE t.id=task AND evidence.accepted AND evidence.outcome='CUSTOMER_ACTION' AND a.state='CUSTOMER_ACTION'
      ON CONFLICT(attempt_id,attempt_version) DO NOTHING;
  END IF;
  RETURN recorded;
END $$;
REVOKE ALL ON FUNCTION payment_customer_action_immutable(),payment_record_result(uuid,uuid,bigint,bigint,text,text,text,text)
  FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION payment_record_result(uuid,uuid,bigint,bigint,text,text,text,text) TO app_user;

CREATE OR REPLACE VIEW payment_execution_facts WITH (security_barrier=true) AS
SELECT o.id AS operation_id,o.organization_id,o.environment,o.payment_id,o.state,o.accounting_status,
  o.review_required,o.capture_journal_id,
  EXISTS(SELECT 1 FROM ledger_journals j WHERE j.payment_id=o.payment_id AND j.effect='FUNDING') AS funding_confirmed,
  CASE WHEN o.state='CUSTOMER_ACTION' THEN (
    SELECT action_url FROM payment_customer_actions a WHERE a.operation_id=o.id
      ORDER BY a.created_at DESC,a.attempt_version DESC LIMIT 1) ELSE NULL END AS customer_action_url
FROM payment_operations o WHERE tenant_allowed(o.organization_id,o.environment,'org:payment:read')
  OR platform_allowed(o.platform_entity_id,o.environment,'platform:payment:execute');
