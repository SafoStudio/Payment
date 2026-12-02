-- GUCs are installed only by the trusted ExecutionContext transaction boundary.
-- SECURITY DEFINER helpers have fixed search paths and never execute dynamic SQL.
CREATE FUNCTION execution_user() RETURNS uuid LANGUAGE sql STABLE AS $$
  SELECT NULLIF(current_setting('app.current_user_id',true),'')::uuid
$$;
CREATE FUNCTION execution_permissions() RETURNS jsonb LANGUAGE sql STABLE AS $$
  SELECT COALESCE(NULLIF(current_setting('app.permissions',true),'')::jsonb,'[]'::jsonb)
$$;
CREATE FUNCTION execution_identity_valid() RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT current_setting('app.actor_kind',true)='USER' AND EXISTS (
    SELECT 1 FROM public.users u WHERE u.id=public.execution_user() AND u.status='ACTIVE'
      AND u.auth_version=NULLIF(current_setting('app.authentication_version',true),'')::bigint)
$$;
CREATE FUNCTION tenant_allowed(org uuid, env text, permission text) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT current_setting('app.scope',true)='ORGANIZATION'
    AND org=NULLIF(current_setting('app.organization_id',true),'')::uuid
    AND env=current_setting('app.environment',true)
    AND public.execution_permissions() ? permission
    AND (
      (public.execution_identity_valid() AND EXISTS (
        SELECT 1 FROM public.organization_memberships m JOIN public.users u ON u.id=m.user_id
        JOIN public.organizations o ON o.id=m.organization_id
        WHERE m.organization_id=org AND m.user_id=public.execution_user() AND m.status='ACTIVE'
          AND m.version=NULLIF(current_setting('app.authorization_version',true),'')::bigint
          AND u.email_verified_at IS NOT NULL AND o.status='ACTIVE'))
      OR (current_setting('app.actor_kind',true)='SERVICE' AND EXISTS (
        SELECT 1 FROM public.service_grants g WHERE g.id=NULLIF(current_setting('app.service_grant_id',true),'')::uuid
          AND g.scope_kind='ORGANIZATION' AND g.organization_id=org AND g.environment=env
          AND g.service_id=NULLIF(current_setting('app.actor_id',true),'')::uuid
          AND g.version=NULLIF(current_setting('app.authorization_version',true),'')::bigint
          AND g.revoked_at IS NULL AND g.expires_at>statement_timestamp() AND permission=ANY(g.permissions)
          AND EXISTS (SELECT 1 FROM public.organizations o WHERE o.id=org AND o.status='ACTIVE')))
    )
$$;
CREATE FUNCTION platform_allowed(entity uuid, env text, permission text) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT current_setting('app.scope',true)='PLATFORM'
    AND entity=NULLIF(current_setting('app.platform_entity_id',true),'')::uuid
    AND env=current_setting('app.environment',true)
    AND public.execution_permissions() ? permission
    AND (
      (public.execution_identity_valid() AND EXISTS (
        SELECT 1 FROM public.platform_user_roles r WHERE r.user_id=public.execution_user() AND (
          (r.role='PLATFORM_ADMIN' AND permission IN ('platform:catalog:manage')) OR
          (r.role='PLATFORM_RISK' AND permission IN ('platform:verification:review','platform:risk:read')) OR
          (r.role='PLATFORM_FINANCE' AND permission IN ('platform:treasury:read','platform:reconciliation:read')))))
      OR (current_setting('app.actor_kind',true)='SERVICE' AND EXISTS (
        SELECT 1 FROM public.service_grants g WHERE g.id=NULLIF(current_setting('app.service_grant_id',true),'')::uuid
          AND g.scope_kind='PLATFORM' AND g.platform_entity_id=entity AND g.environment=env
          AND g.service_id=NULLIF(current_setting('app.actor_id',true),'')::uuid
          AND g.version=NULLIF(current_setting('app.authorization_version',true),'')::bigint
          AND g.revoked_at IS NULL AND g.expires_at>statement_timestamp() AND permission=ANY(g.permissions)))
    )
$$;
CREATE FUNCTION platform_identity_allowed(permission text) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT current_setting('app.scope',true)='PLATFORM' AND public.execution_identity_valid()
    AND public.execution_permissions() ? permission
    AND permission IN ('platform:user:read','platform:user:manage')
    AND EXISTS (SELECT 1 FROM public.platform_user_roles WHERE user_id=public.execution_user() AND role='PLATFORM_ADMIN')
$$;

ALTER TABLE users ENABLE ROW LEVEL SECURITY;
ALTER TABLE users FORCE ROW LEVEL SECURITY;
CREATE POLICY user_select ON users FOR SELECT USING (
  id=execution_user() AND execution_identity_valid() OR platform_identity_allowed('platform:user:read'));
CREATE POLICY user_insert ON users FOR INSERT WITH CHECK (
  platform_identity_allowed('platform:user:manage'));
CREATE POLICY user_update ON users FOR UPDATE USING (
  id=execution_user() AND execution_identity_valid() OR platform_identity_allowed('platform:user:manage'))
WITH CHECK (id=execution_user() OR platform_identity_allowed('platform:user:manage'));
GRANT SELECT,INSERT,UPDATE ON users TO app_user;

-- Exact authentication lookups are separate from a tenant directory. No table scans,
-- role assignment, password reset, or token writes through runtime table grants.
CREATE FUNCTION auth_find_user(email text) RETURNS SETOF users
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT u.* FROM public.users u WHERE u.email=$1
$$;
CREATE FUNCTION auth_phone_exists(phone text) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT EXISTS(SELECT 1 FROM public.users u WHERE u.phone=$1)
$$;
CREATE FUNCTION auth_platform_roles(actor uuid) RETURNS SETOF platform_user_roles
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT r.* FROM public.platform_user_roles r WHERE r.user_id=actor
$$;
CREATE FUNCTION member_identity(ids uuid[]) RETURNS TABLE (
  id uuid,email varchar,full_name text,active boolean,email_verified boolean,auth_version bigint)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT u.id,u.email,u.first_name || ' ' || u.last_name,u.status='ACTIVE',u.email_verified_at IS NOT NULL,u.auth_version
  FROM public.users u WHERE u.id=ANY(ids) AND public.execution_identity_valid() AND (
    u.id=public.execution_user() OR public.platform_identity_allowed('platform:user:read') OR
    (current_setting('app.scope',true)='ORGANIZATION' AND public.tenant_allowed(
      NULLIF(current_setting('app.organization_id',true),'')::uuid,current_setting('app.environment',true),'org:member:read') AND EXISTS (
      SELECT 1 FROM public.organization_memberships m WHERE m.user_id=u.id
        AND m.organization_id=NULLIF(current_setting('app.organization_id',true),'')::uuid)) OR
    (current_setting('app.scope',true)='ORGANIZATION' AND EXISTS (
      SELECT 1 FROM public.organization_invitations i WHERE i.invited_by=u.id
        AND i.organization_id=NULLIF(current_setting('app.organization_id',true),'')::uuid
        AND i.email=current_setting('app.current_email',true) AND i.status='PENDING' AND i.expires_at>now())))
$$;
CREATE FUNCTION issue_identity_token(email text,purpose text,hash text,expires timestamptz) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE u public.users;
BEGIN
  IF purpose NOT IN ('VERIFY_EMAIL','RESET_PASSWORD') OR hash !~ '^[0-9a-f]{64}$'
    OR expires<=now() OR expires>now()+(CASE WHEN purpose='RESET_PASSWORD' THEN interval '16 minutes' ELSE interval '31 minutes' END)
    THEN RETURN false; END IF;
  SELECT * INTO u FROM public.users WHERE users.email=$1 FOR UPDATE;
  IF NOT FOUND OR u.status<>'ACTIVE' OR (purpose='VERIFY_EMAIL' AND u.email_verified_at IS NOT NULL) THEN RETURN false; END IF;
  UPDATE public.identity_tokens t SET revoked_at=now() WHERE t.user_id=u.id AND t.purpose=$2
    AND t.consumed_at IS NULL AND t.revoked_at IS NULL;
  INSERT INTO public.identity_tokens(id,user_id,purpose,token_hash,expires_at)
    VALUES(gen_random_uuid(),u.id,$2,hash,expires);
  RETURN true;
END $$;
CREATE FUNCTION consume_identity_token(hash text,purpose text,password text) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE target uuid; consumed uuid;
BEGIN
  IF purpose NOT IN ('VERIFY_EMAIL','RESET_PASSWORD') OR hash !~ '^[0-9a-f]{64}$'
    OR (purpose='RESET_PASSWORD' AND (password IS NULL OR length(password)<50)) THEN RETURN false; END IF;
  SELECT user_id INTO target FROM public.identity_tokens t WHERE t.token_hash=hash AND t.purpose=$2;
  IF target IS NULL THEN RETURN false; END IF;
  PERFORM 1 FROM public.users WHERE id=target AND status='ACTIVE' FOR UPDATE;
  IF NOT FOUND THEN RETURN false; END IF;
  UPDATE public.identity_tokens t SET consumed_at=now() WHERE t.token_hash=hash AND t.purpose=$2
    AND consumed_at IS NULL AND revoked_at IS NULL AND expires_at>now() RETURNING t.id INTO consumed;
  IF consumed IS NULL THEN RETURN false; END IF;
  UPDATE public.users SET email_verified_at=now(),updated_at=now(),
    password_hash=CASE WHEN $2='RESET_PASSWORD' THEN password ELSE password_hash END,
    auth_version=auth_version+CASE WHEN $2='RESET_PASSWORD' THEN 1 ELSE 0 END WHERE id=target;
  IF purpose='RESET_PASSWORD' THEN
    UPDATE public.identity_tokens SET revoked_at=now() WHERE user_id=target AND consumed_at IS NULL AND revoked_at IS NULL;
  END IF;
  RETURN true;
END $$;

ALTER TABLE platform_user_roles ENABLE ROW LEVEL SECURITY;
ALTER TABLE platform_user_roles FORCE ROW LEVEL SECURITY;
CREATE POLICY roles_select ON platform_user_roles FOR SELECT USING (
  user_id=execution_user() AND execution_identity_valid() OR platform_identity_allowed('platform:user:read'));
GRANT SELECT ON platform_user_roles TO app_user;
-- No direct grants on identity_tokens or service_grants.

DO $$ DECLARE t text; BEGIN
  FOREACH t IN ARRAY ARRAY['platform_entities','providers','provider_accounts','provider_credentials',
    'merchant_provider_accounts','books','ledger_accounts','payments','refunds','routing_rules',
    'pricing_policies','fee_agreements','fees','idempotency_keys','outbox_events',
    'service_grants','worker_tasks','audit_log','notifications'] LOOP
    EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY',t);
    EXECUTE format('ALTER TABLE public.%I FORCE ROW LEVEL SECURITY',t);
  END LOOP;
END $$;

CREATE POLICY platform_entity_select ON platform_entities FOR SELECT USING (
  platform_allowed(id,current_setting('app.environment',true),'platform:catalog:manage')
  OR platform_allowed(id,current_setting('app.environment',true),'platform:treasury:read')
  OR platform_allowed(id,current_setting('app.environment',true),'platform:risk:read'));
CREATE POLICY catalog_select ON providers FOR SELECT USING (
  execution_identity_valid() AND current_setting('app.scope',true) IN ('ORGANIZATION','PLATFORM'));
GRANT SELECT ON platform_entities,providers TO app_user;
CREATE POLICY account_read ON provider_accounts FOR SELECT USING (
  platform_allowed(platform_entity_id,environment,'platform:catalog:manage')
  OR platform_allowed(platform_entity_id,environment,'platform:treasury:read'));
CREATE POLICY account_insert ON provider_accounts FOR INSERT WITH CHECK (
  platform_allowed(platform_entity_id,environment,'platform:catalog:manage'));
CREATE POLICY account_update ON provider_accounts FOR UPDATE USING (
  platform_allowed(platform_entity_id,environment,'platform:catalog:manage')) WITH CHECK (
  platform_allowed(platform_entity_id,environment,'platform:catalog:manage'));
GRANT SELECT,INSERT ON provider_accounts TO app_user;
GRANT UPDATE(status,sales_enabled,refunds_enabled,version) ON provider_accounts TO app_user;
-- Credential operations remain closed until the dedicated lifecycle service in stage 05.
-- There is intentionally no runtime grant or permissive policy on provider_credentials.
CREATE POLICY binding_select ON merchant_provider_accounts FOR SELECT USING (
  tenant_allowed(organization_id,environment,'org:provider_connection:read')
  OR tenant_allowed(organization_id,environment,'org:payment:create')
  OR platform_allowed(platform_entity_id,environment,'platform:verification:review'));
CREATE POLICY binding_insert ON merchant_provider_accounts FOR INSERT WITH CHECK (
  platform_allowed(platform_entity_id,environment,'platform:verification:review'));
CREATE POLICY binding_update ON merchant_provider_accounts FOR UPDATE USING (
  platform_allowed(platform_entity_id,environment,'platform:verification:review')) WITH CHECK (
  platform_allowed(platform_entity_id,environment,'platform:verification:review'));
GRANT SELECT,INSERT ON merchant_provider_accounts TO app_user;
GRANT UPDATE(verification_status,sales_enabled,refunds_enabled,version) ON merchant_provider_accounts TO app_user;
CREATE POLICY book_select ON books FOR SELECT USING (platform_allowed(platform_entity_id,environment,'platform:treasury:read'));
CREATE POLICY ledger_account_select ON ledger_accounts FOR SELECT USING (platform_allowed(platform_entity_id,environment,'platform:treasury:read'));
GRANT SELECT ON books,ledger_accounts TO app_user;
-- Only attributed merchant account metadata; pooled assets/book internals never reach tenants.
CREATE VIEW merchant_accounts WITH (security_barrier=true) AS
  SELECT id,organization_id,environment,currency,account_kind FROM ledger_accounts
  WHERE organization_id IS NOT NULL AND tenant_allowed(organization_id,environment,'org:ledger:read');
GRANT SELECT ON merchant_accounts TO app_user;

CREATE POLICY payment_select ON payments FOR SELECT USING (tenant_allowed(organization_id,environment,'org:payment:read'));
CREATE POLICY payment_insert ON payments FOR INSERT WITH CHECK (tenant_allowed(organization_id,environment,'org:payment:create'));
CREATE POLICY payment_update ON payments FOR UPDATE USING (tenant_allowed(organization_id,environment,'org:payment:cancel'))
  WITH CHECK (tenant_allowed(organization_id,environment,'org:payment:cancel'));
GRANT SELECT,INSERT ON payments TO app_user;
GRANT UPDATE(status,version,updated_at) ON payments TO app_user;
CREATE POLICY refund_select ON refunds FOR SELECT USING (tenant_allowed(organization_id,environment,'org:refund:read'));
CREATE POLICY refund_insert ON refunds FOR INSERT WITH CHECK (tenant_allowed(organization_id,environment,'org:refund:request'));
GRANT SELECT,INSERT ON refunds TO app_user;
CREATE POLICY routing_select ON routing_rules FOR SELECT USING (tenant_allowed(organization_id,environment,'org:routing:read'));
CREATE POLICY routing_insert ON routing_rules FOR INSERT WITH CHECK (tenant_allowed(organization_id,environment,'org:routing:write'));
CREATE POLICY routing_update ON routing_rules FOR UPDATE USING (tenant_allowed(organization_id,environment,'org:routing:write'))
  WITH CHECK (tenant_allowed(organization_id,environment,'org:routing:write'));
CREATE POLICY routing_delete ON routing_rules FOR DELETE USING (tenant_allowed(organization_id,environment,'org:routing:write'));
GRANT SELECT,INSERT,DELETE ON routing_rules TO app_user;
GRANT UPDATE(priority,enabled,version) ON routing_rules TO app_user;
CREATE POLICY pricing_select ON pricing_policies FOR SELECT USING (platform_allowed(platform_entity_id,environment,'platform:treasury:read'));
CREATE POLICY agreement_select ON fee_agreements FOR SELECT USING (tenant_allowed(organization_id,environment,'org:fee:read'));
CREATE POLICY fee_select ON fees FOR SELECT USING (tenant_allowed(organization_id,environment,'org:fee:read'));
GRANT SELECT ON pricing_policies,fee_agreements,fees TO app_user;

CREATE FUNCTION tenant_execution(org uuid, env text) RETURNS boolean LANGUAGE sql STABLE AS $$
  SELECT tenant_allowed(org,env,'org:payment:create') OR tenant_allowed(org,env,'org:refund:request')
    OR tenant_allowed(org,env,'org:payout:request')
$$;
CREATE FUNCTION idempotency_allowed(org uuid,env text,operation text) RETURNS boolean LANGUAGE sql STABLE AS $$
  SELECT CASE operation
    WHEN 'payment:create' THEN tenant_allowed(org,env,'org:payment:create')
    WHEN 'refund:request' THEN tenant_allowed(org,env,'org:refund:request')
    WHEN 'payout:request' THEN tenant_allowed(org,env,'org:payout:request')
    ELSE false END
$$;
CREATE POLICY idempotency_select ON idempotency_keys FOR SELECT USING (idempotency_allowed(organization_id,environment,operation));
CREATE POLICY idempotency_insert ON idempotency_keys FOR INSERT WITH CHECK (idempotency_allowed(organization_id,environment,operation));
CREATE POLICY idempotency_update ON idempotency_keys FOR UPDATE USING (idempotency_allowed(organization_id,environment,operation))
  WITH CHECK (idempotency_allowed(organization_id,environment,operation));
CREATE POLICY idempotency_delete ON idempotency_keys FOR DELETE USING (idempotency_allowed(organization_id,environment,operation) AND expires_at<now());
GRANT SELECT,INSERT,DELETE ON idempotency_keys TO app_user;
GRANT UPDATE(status,response) ON idempotency_keys TO app_user;

CREATE FUNCTION scoped_execution(kind text, id uuid, env text) RETURNS boolean LANGUAGE sql STABLE AS $$
  SELECT (kind='ORGANIZATION' AND (tenant_execution(id,env) OR tenant_allowed(id,env,'org:task:execute'))) OR
    (kind='PLATFORM' AND (platform_allowed(id,env,'platform:catalog:manage') OR platform_allowed(id,env,'platform:task:execute')))
$$;
CREATE POLICY outbox_select ON outbox_events FOR SELECT USING (scoped_execution(scope_kind,scope_id,environment));
CREATE POLICY outbox_insert ON outbox_events FOR INSERT WITH CHECK (
  scoped_execution(scope_kind,scope_id,environment) AND actor_id=NULLIF(current_setting('app.actor_id',true),'')::uuid
    AND actor_kind=current_setting('app.actor_kind',true));
GRANT SELECT,INSERT ON outbox_events TO app_user;
CREATE POLICY task_select ON worker_tasks FOR SELECT USING (scoped_execution(scope_kind,scope_id,environment)
  AND current_setting('app.actor_kind',true)='SERVICE'
  AND service_grant_id=NULLIF(current_setting('app.service_grant_id',true),'')::uuid
  AND service_id=NULLIF(current_setting('app.actor_id',true),'')::uuid);
CREATE POLICY task_insert ON worker_tasks FOR INSERT WITH CHECK (scoped_execution(scope_kind,scope_id,environment));
CREATE POLICY task_update ON worker_tasks FOR UPDATE USING (
  scoped_execution(scope_kind,scope_id,environment) AND current_setting('app.actor_kind',true)='SERVICE'
    AND service_id=NULLIF(current_setting('app.actor_id',true),'')::uuid
    AND service_grant_id=NULLIF(current_setting('app.service_grant_id',true),'')::uuid)
  WITH CHECK (scoped_execution(scope_kind,scope_id,environment));
GRANT SELECT,INSERT ON worker_tasks TO app_user;
GRANT UPDATE(status,next_attempt_at,lease_token,lease_until,current_step,state,last_error_code) ON worker_tasks TO app_user;

CREATE POLICY audit_read ON audit_log FOR SELECT USING (
  scope_kind='ORGANIZATION' AND tenant_allowed(scope_id,environment,'org:audit:read') OR
  scope_kind='PLATFORM' AND platform_allowed(scope_id,environment,'platform:reconciliation:read'));
CREATE POLICY audit_insert ON audit_log FOR INSERT WITH CHECK (
  actor_id=NULLIF(current_setting('app.actor_id',true),'')::uuid AND actor_kind=current_setting('app.actor_kind',true)
  AND (scoped_execution(scope_kind,scope_id,environment) OR
    -- Metadata onboarding uses an empty-permission context, after inserting membership.
    (scope_kind='ORGANIZATION' AND current_setting('app.scope',true)='ORGANIZATION'
      AND scope_id=NULLIF(current_setting('app.organization_id',true),'')::uuid
      AND environment=current_setting('app.environment',true) AND execution_identity_valid()
      AND EXISTS(SELECT 1 FROM organization_memberships m WHERE m.organization_id=scope_id
        AND m.user_id=execution_user() AND m.status='ACTIVE'))));
GRANT SELECT,INSERT ON audit_log TO app_user;
CREATE POLICY notification_select ON notifications FOR SELECT USING (
  tenant_allowed(organization_id,environment,'org:notification:read') AND recipient_id=execution_user());
CREATE POLICY notification_update ON notifications FOR UPDATE USING (
  tenant_allowed(organization_id,environment,'org:notification:read') AND recipient_id=execution_user())
  WITH CHECK (tenant_allowed(organization_id,environment,'org:notification:read') AND recipient_id=execution_user());
GRANT SELECT ON notifications TO app_user;
GRANT UPDATE(read_at) ON notifications TO app_user;

-- ON CONFLICT consults SELECT policies even for an insert. A delivery command
-- must not grant workers access to recipients' personal notification messages.
CREATE FUNCTION deliver_notification(event uuid,recipient uuid,message text) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid := NULLIF(current_setting('app.organization_id',true),'')::uuid;
        env text := current_setting('app.environment',true);
        affected integer;
BEGIN
  IF current_setting('app.actor_kind',true) IS DISTINCT FROM 'SERVICE'
    OR public.tenant_allowed(org,env,'org:notification:deliver') IS NOT TRUE
    OR NOT EXISTS (SELECT 1 FROM public.organization_memberships m WHERE m.organization_id=org AND m.user_id=recipient AND m.status='ACTIVE')
    OR NOT EXISTS (SELECT 1 FROM public.outbox_events e WHERE e.id=event AND e.scope_kind='ORGANIZATION' AND e.scope_id=org AND e.environment=env)
  THEN RAISE EXCEPTION 'Notification delivery denied' USING ERRCODE='42501'; END IF;
  INSERT INTO public.notifications(id,organization_id,environment,recipient_id,event_id,message)
    VALUES(gen_random_uuid(),org,env,recipient,event,message)
    ON CONFLICT(organization_id,environment,event_id,recipient_id) DO NOTHING;
  GET DIAGNOSTICS affected=ROW_COUNT;
  RETURN affected=1;
END $$;

-- A queue credential can claim only tasks assigned to a current explicit service grant.
-- It has no SELECT/DML grants on business tables and cannot install a tenant bypass.
CREATE FUNCTION claim_worker_task(service uuid, kind text, seconds integer)
RETURNS TABLE(id uuid,scope_kind varchar,scope_id uuid,environment varchar,task_kind varchar,
  task_type varchar,aggregate_id uuid,service_grant_id uuid,service_id uuid,
  grant_version bigint,permissions text[],correlation_id varchar,causation_id varchar,
  lease_token uuid,lease_until timestamptz,fence bigint)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE target uuid;
BEGIN
  IF seconds<1 OR seconds>300 OR kind NOT IN ('SAGA','OUTBOX') THEN
    RAISE EXCEPTION 'Invalid claim' USING ERRCODE='22023'; END IF;
  IF NOT EXISTS (SELECT 1 FROM public.worker_assignments a WHERE a.login_role=session_user AND a.service_id=service) THEN
    RETURN; END IF;
  SELECT t.id INTO target FROM public.worker_tasks t JOIN public.service_grants g ON g.id=t.service_grant_id
  WHERE t.service_id=service AND t.task_kind=kind AND t.next_attempt_at<=now()
    AND (t.status='PENDING' OR t.status='LEASED' AND t.lease_until<=now())
    AND g.revoked_at IS NULL AND g.expires_at>now()
    AND (t.scope_kind='PLATFORM' OR EXISTS (
      SELECT 1 FROM public.organizations o WHERE o.id=t.organization_id AND o.status='ACTIVE'))
  ORDER BY t.next_attempt_at,t.created_at,t.id LIMIT 1 FOR UPDATE OF t SKIP LOCKED;
  IF target IS NULL THEN RETURN; END IF;
  RETURN QUERY WITH claimed AS (
    UPDATE public.worker_tasks t SET status='LEASED',lease_token=gen_random_uuid(),
      lease_until=now()+make_interval(secs=>seconds),fence=t.fence+1,attempts=t.attempts+1
    WHERE t.id=target RETURNING t.*)
  SELECT t.id,t.scope_kind,t.scope_id,t.environment,t.task_kind,t.task_type,t.aggregate_id,
    g.id,g.service_id,g.version,g.permissions,t.correlation_id,t.causation_id,t.lease_token,t.lease_until,t.fence
  FROM claimed t JOIN public.service_grants g ON g.id=t.service_grant_id;
END $$;

-- Owner-only functions are not accidentally inherited via PUBLIC, including trigger helpers.
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA public FROM PUBLIC;
GRANT EXECUTE ON FUNCTION execution_user(),execution_permissions(),execution_identity_valid(),
  tenant_allowed(uuid,text,text),platform_allowed(uuid,text,text),platform_identity_allowed(text),
  tenant_execution(uuid,text),idempotency_allowed(uuid,text,text),scoped_execution(text,uuid,text),auth_find_user(text),auth_phone_exists(text),
  auth_platform_roles(uuid),member_identity(uuid[]),issue_identity_token(text,text,text,timestamptz),
  consume_identity_token(text,text,text),deliver_notification(uuid,uuid,text) TO app_user;
GRANT EXECUTE ON FUNCTION claim_worker_task(uuid,text,integer) TO app_worker;
REVOKE ALL ON flyway_schema_history FROM app_user,app_worker;
