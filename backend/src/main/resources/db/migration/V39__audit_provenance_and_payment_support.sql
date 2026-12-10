ALTER TABLE audit_log
  ADD COLUMN subject_organization_id uuid REFERENCES organizations(id),
  ADD COLUMN service_grant_id uuid REFERENCES service_grants(id),
  ADD COLUMN automation_run_id uuid,
  ADD COLUMN initiated_by uuid,
  ADD COLUMN approval_id uuid REFERENCES ledger_approvals(id),
  ADD COLUMN reason_code varchar(80) CHECK(reason_code ~ '^[A-Z0-9_]{1,80}$'),
  ADD COLUMN source varchar(16) CHECK(source IN ('USER','API_KEY','SERVICE','SYSTEM_RULE','AI'));

CREATE FUNCTION audit_capture_provenance() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$
BEGIN
  IF current_user IN ('app_user','app_worker') THEN
    NEW.subject_organization_id:=NULL;
    NEW.approval_id:=NULL;
    NEW.reason_code:=NULL;
    NEW.source:=NULL;
  END IF;
  NEW.source:=COALESCE(NEW.source,NEW.actor_kind);
  NEW.subject_organization_id:=COALESCE(NEW.subject_organization_id,NEW.organization_id);
  NEW.service_grant_id:=NULL;
  NEW.automation_run_id:=NULL;
  NEW.initiated_by:=NULL;
  IF NEW.actor_kind='SERVICE' AND NEW.actor_id=NULLIF(current_setting('app.actor_id',true),'')::uuid THEN
    NEW.service_grant_id:=NULLIF(current_setting('app.service_grant_id',true),'')::uuid;
    NEW.automation_run_id:=NULLIF(current_setting('app.automation_run_id',true),'')::uuid;
    NEW.initiated_by:=NULLIF(current_setting('app.initiated_by',true),'')::uuid;
    IF NEW.service_grant_id IS NOT NULL AND NEW.automation_run_id IS NOT NULL
      AND current_setting('app.automation_source',true) IN ('SYSTEM_RULE','AI') THEN
      NEW.source:=current_setting('app.automation_source',true);
    END IF;
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER audit_capture_provenance BEFORE INSERT ON audit_log
  FOR EACH ROW EXECUTE FUNCTION audit_capture_provenance();
REVOKE ALL ON FUNCTION audit_capture_provenance() FROM PUBLIC,app_user,app_worker;

CREATE FUNCTION audit_independent_ledger_approval() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
  INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,subject_organization_id,environment,
    subject_id,action,result,actor_kind,actor_id,correlation_id,approval_id,reason_code)
    VALUES(gen_random_uuid(),'PLATFORM',NEW.platform_entity_id,NEW.platform_entity_id,NEW.organization_id,NEW.environment,
      NEW.id,'LEDGER_APPROVAL_GRANTED','SUCCESS','USER',NEW.approved_by,
      COALESCE(NULLIF(current_setting('app.correlation_id',true),''),gen_random_uuid()::text),
      NEW.id,'INDEPENDENT_APPROVAL');
  RETURN NULL;
END $$;
CREATE TRIGGER audit_independent_ledger_approval AFTER UPDATE OF state ON ledger_approvals
  FOR EACH ROW WHEN (OLD.state='PENDING' AND NEW.state='APPROVED')
  EXECUTE FUNCTION audit_independent_ledger_approval();
REVOKE ALL ON FUNCTION audit_independent_ledger_approval() FROM PUBLIC,app_user,app_worker;

CREATE TABLE payment_support_grants (
  id uuid PRIMARY KEY,
  organization_id uuid NOT NULL REFERENCES organizations(id),
  platform_entity_id uuid NOT NULL REFERENCES platform_entities(id),
  environment varchar(8) NOT NULL CHECK(environment='SANDBOX'),
  payment_id uuid NOT NULL REFERENCES payments(id),
  support_user_id uuid NOT NULL REFERENCES users(id),
  granted_by uuid NOT NULL REFERENCES users(id),
  expires_at timestamptz NOT NULL,
  revoked_at timestamptz
);
REVOKE ALL ON TABLE payment_support_grants FROM PUBLIC,app_user,app_worker;

CREATE FUNCTION payment_support_owner(org uuid,permission text) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT current_setting('app.scope',true)='ORGANIZATION'
    AND org=NULLIF(current_setting('app.organization_id',true),'')::uuid
    AND current_setting('app.environment',true)='SANDBOX'
    AND current_setting('app.actor_kind',true)='USER'
    AND public.execution_identity_valid() AND public.execution_permissions() ? permission
    AND EXISTS(SELECT 1 FROM public.organization_memberships m JOIN public.organizations o ON o.id=m.organization_id
      WHERE m.organization_id=org AND m.user_id=public.execution_user() AND m.status='ACTIVE'
        AND m.role='OWNER' AND o.status='ACTIVE'
        AND m.version=NULLIF(current_setting('app.authorization_version',true),'')::bigint)
$$;
REVOKE ALL ON FUNCTION payment_support_owner(uuid,text) FROM PUBLIC,app_user,app_worker;

CREATE FUNCTION grant_payment_support(payment uuid,recipient uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid:=NULLIF(current_setting('app.organization_id',true),'')::uuid;
  actor uuid:=public.execution_user(); entity uuid; grant_id uuid;
  signed_in timestamptz:=NULLIF(current_setting('app.authenticated_at',true),'')::timestamptz;
BEGIN
  IF current_setting('app.actor_kind',true) IS DISTINCT FROM 'USER'
    OR public.payment_support_owner(org,'org:support_access:grant') IS NOT TRUE
    OR signed_in IS NULL OR signed_in>clock_timestamp() OR signed_in<=clock_timestamp()-interval '10 minutes' THEN
    RAISE EXCEPTION 'Recent organization owner sign-in required' USING ERRCODE='42501';
  END IF;
  SELECT p.platform_entity_id INTO entity FROM public.payments p
    WHERE p.id=payment AND p.organization_id=org AND p.environment='SANDBOX';
  IF NOT FOUND OR NOT EXISTS(SELECT 1 FROM public.users u JOIN public.platform_user_roles r ON r.user_id=u.id
      WHERE u.id=recipient AND u.status='ACTIVE' AND u.email_verified_at IS NOT NULL AND r.role='PLATFORM_SUPPORT') THEN
    RAISE EXCEPTION 'Payment or support recipient unavailable' USING ERRCODE='42501';
  END IF;
  PERFORM pg_advisory_xact_lock(hashtextextended(payment::text||'/'||recipient::text,39));
  SELECT g.id INTO grant_id FROM public.payment_support_grants g
    WHERE g.payment_id=payment AND g.support_user_id=recipient AND g.organization_id=org
      AND g.revoked_at IS NULL AND g.expires_at>clock_timestamp();
  IF FOUND THEN RETURN grant_id; END IF;
  grant_id:=gen_random_uuid();
  INSERT INTO public.payment_support_grants VALUES
    (grant_id,org,entity,'SANDBOX',payment,recipient,actor,clock_timestamp()+interval '1 hour',NULL);
  INSERT INTO public.audit_log(id,scope_kind,scope_id,organization_id,environment,subject_id,action,result,actor_kind,
    actor_id,correlation_id,causation_id,reason_code)
    VALUES(gen_random_uuid(),'ORGANIZATION',org,org,'SANDBOX',payment,'PAYMENT_SUPPORT_GRANTED','SUCCESS','USER',
      actor,current_setting('app.correlation_id',true),grant_id::text,'PAYMENT_INVESTIGATION');
  RETURN grant_id;
END $$;

CREATE FUNCTION revoke_payment_support(grant_id uuid) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid:=NULLIF(current_setting('app.organization_id',true),'')::uuid; payment uuid;
BEGIN
  IF current_setting('app.actor_kind',true) IS DISTINCT FROM 'USER'
    OR public.payment_support_owner(org,'org:support_access:grant') IS NOT TRUE THEN
    RAISE EXCEPTION 'Organization owner required' USING ERRCODE='42501';
  END IF;
  UPDATE public.payment_support_grants SET revoked_at=clock_timestamp()
    WHERE id=grant_id AND organization_id=org AND environment='SANDBOX' AND revoked_at IS NULL
    RETURNING payment_id INTO payment;
  IF NOT FOUND THEN RETURN false; END IF;
  INSERT INTO public.audit_log(id,scope_kind,scope_id,organization_id,environment,subject_id,action,result,actor_kind,
    actor_id,correlation_id,causation_id,reason_code)
    VALUES(gen_random_uuid(),'ORGANIZATION',org,org,'SANDBOX',payment,'PAYMENT_SUPPORT_REVOKED','SUCCESS','USER',
      public.execution_user(),current_setting('app.correlation_id',true),grant_id::text,'OWNER_REVOKED');
  RETURN true;
END $$;

CREATE FUNCTION list_payment_support(payment uuid)
RETURNS TABLE(id uuid,support_user_id uuid,expires_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid:=NULLIF(current_setting('app.organization_id',true),'')::uuid;
BEGIN
  IF current_setting('app.actor_kind',true) IS DISTINCT FROM 'USER'
    OR public.payment_support_owner(org,'org:support_access:read') IS NOT TRUE THEN
    RAISE EXCEPTION 'Organization owner required' USING ERRCODE='42501';
  END IF;
  RETURN QUERY SELECT g.id,g.support_user_id,g.expires_at FROM public.payment_support_grants g
    WHERE g.organization_id=org AND g.payment_id=payment AND g.revoked_at IS NULL
      AND g.expires_at>statement_timestamp() ORDER BY g.expires_at DESC,g.id LIMIT 50;
END $$;

CREATE FUNCTION operational_payment_timeline(payment uuid,support_grant uuid) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=NULLIF(current_setting('app.platform_entity_id',true),'')::uuid;
  actor uuid:=public.execution_user(); p public.payment_operations; support boolean:=support_grant IS NOT NULL;
  granted_org uuid;
BEGIN
  IF current_setting('app.scope',true) IS DISTINCT FROM 'PLATFORM'
    OR current_setting('app.environment',true) IS DISTINCT FROM 'SANDBOX'
    OR current_setting('app.actor_kind',true) IS DISTINCT FROM 'USER'
    OR public.execution_identity_valid() IS NOT TRUE THEN
    RAISE EXCEPTION 'Scoped platform user required' USING ERRCODE='42501';
  END IF;
  IF support THEN
    IF NOT COALESCE(public.execution_permissions() ? 'platform:case:read',false)
      OR NOT EXISTS(SELECT 1 FROM public.platform_user_roles WHERE user_id=actor AND role='PLATFORM_SUPPORT') THEN
      RAISE EXCEPTION 'Support access denied' USING ERRCODE='42501';
    END IF;
    SELECT g.organization_id INTO granted_org FROM public.payment_support_grants g WHERE g.id=support_grant AND g.payment_id=payment
      AND (g.platform_entity_id,g.environment)=(entity,'SANDBOX')
      AND g.support_user_id=actor AND g.revoked_at IS NULL AND g.expires_at>clock_timestamp() FOR SHARE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Support access denied' USING ERRCODE='42501'; END IF;
  ELSIF public.platform_allowed(entity,'SANDBOX','platform:reconciliation:read') IS NOT TRUE THEN
    RAISE EXCEPTION 'Reconciliation access denied' USING ERRCODE='42501';
  END IF;
  SELECT * INTO p FROM public.payment_operations o
    WHERE o.payment_id=payment AND o.platform_entity_id=entity AND o.environment='SANDBOX'
      AND (NOT support OR o.organization_id=granted_org);
  IF NOT FOUND THEN RETURN NULL; END IF;
  INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,subject_organization_id,environment,subject_id,
    action,result,actor_kind,actor_id,correlation_id,causation_id,reason_code)
    VALUES(gen_random_uuid(),'PLATFORM',entity,entity,p.organization_id,'SANDBOX',payment,
      CASE WHEN support THEN 'PAYMENT_SUPPORT_VIEWED' ELSE 'PAYMENT_OPERATIONS_VIEWED' END,
      'SUCCESS','USER',actor,current_setting('app.correlation_id',true),support_grant::text,'PAYMENT_INVESTIGATION');
  IF support THEN
    INSERT INTO public.audit_log(id,scope_kind,scope_id,organization_id,environment,subject_id,action,result,actor_kind,
      actor_id,correlation_id,causation_id,reason_code)
      VALUES(gen_random_uuid(),'ORGANIZATION',p.organization_id,p.organization_id,'SANDBOX',payment,
        'PAYMENT_SUPPORT_VIEWED','SUCCESS','USER',actor,current_setting('app.correlation_id',true),
        support_grant::text,'PAYMENT_INVESTIGATION');
  END IF;
  RETURN jsonb_build_object('paymentId',payment,'state',p.state,'accountingStatus',p.accounting_status,
    'reviewRequired',p.review_required,'attempts',(
      SELECT COALESCE(jsonb_agg(jsonb_build_object('number',a.attempt_number,'state',a.state,'adapter',a.adapter_key,
        'observations',(SELECT COALESCE(jsonb_agg(to_jsonb(o) ORDER BY o."at" DESC),'[]'::jsonb) FROM (
          SELECT created_at AS "at",outcome,accepted FROM public.provider_attempt_observations
          WHERE attempt_id=a.id ORDER BY attempt_version DESC LIMIT 20
        ) o)) ORDER BY a.attempt_number),'[]'::jsonb)
      FROM public.provider_attempts a WHERE a.operation_id=p.id));
END $$;

REVOKE ALL ON FUNCTION grant_payment_support(uuid,uuid),revoke_payment_support(uuid),list_payment_support(uuid),
  operational_payment_timeline(uuid,uuid) FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION grant_payment_support(uuid,uuid),revoke_payment_support(uuid),list_payment_support(uuid),
  operational_payment_timeline(uuid,uuid) TO app_user;
