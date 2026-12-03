CREATE FUNCTION audit_ledger_approval() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
  INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,environment,subject_id,action,result,
    actor_kind,actor_id,correlation_id,causation_id)
  VALUES(gen_random_uuid(),'PLATFORM',NEW.platform_entity_id,NEW.platform_entity_id,NEW.environment,NEW.id,
    CASE TG_OP WHEN 'INSERT' THEN 'LEDGER_APPROVAL_PREPARED' ELSE 'LEDGER_APPROVED' END,'SUCCESS',
    current_setting('app.actor_kind',true),NULLIF(current_setting('app.actor_id',true),'')::uuid,
    current_setting('app.correlation_id',true),NEW.evidence_event_id::text);
  RETURN NULL;
END $$;
CREATE TRIGGER ledger_approval_audit AFTER INSERT OR UPDATE ON ledger_approvals
  FOR EACH ROW EXECUTE FUNCTION audit_ledger_approval();
REVOKE ALL ON FUNCTION audit_ledger_approval() FROM PUBLIC,app_user,app_worker;
