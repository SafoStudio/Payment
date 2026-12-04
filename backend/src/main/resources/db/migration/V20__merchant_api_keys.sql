-- First merchant API slice is SANDBOX read-only. No money command grants or automatic workers.
CREATE TABLE merchant_api_keys (
  id uuid PRIMARY KEY,organization_id uuid NOT NULL REFERENCES organizations(id),
  environment varchar(8) NOT NULL CHECK(environment='SANDBOX'),
  label varchar(100) NOT NULL CHECK(btrim(label)<>''),public_prefix varchar(48) NOT NULL UNIQUE,
  secret_hash varchar(64) NOT NULL CHECK(secret_hash ~ '^[0-9a-f]{64}$'),
  scopes text[] NOT NULL CHECK(cardinality(scopes) BETWEEN 1 AND 2
    AND scopes <@ ARRAY['org:payment:read','org:refund:read']::text[]
    AND (NOT scopes @> ARRAY['org:refund:read']::text[] OR scopes @> ARRAY['org:payment:read']::text[])),
  created_by uuid NOT NULL REFERENCES users(id),created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  expires_at timestamptz NOT NULL,revoked_at timestamptz,last_used_at timestamptz,
  version bigint NOT NULL DEFAULT 0 CHECK(version>=0),replaced_by uuid,
  rate_window timestamptz,rate_count integer NOT NULL DEFAULT 0 CHECK(rate_count BETWEEN 0 AND 120),
  CHECK(replaced_by IS NULL OR revoked_at IS NOT NULL),
  UNIQUE(organization_id,environment,id),
  FOREIGN KEY(organization_id,environment,replaced_by) REFERENCES merchant_api_keys(organization_id,environment,id)
);
CREATE INDEX ix_merchant_api_key_metadata ON merchant_api_keys
  (organization_id,environment,revoked_at NULLS FIRST,created_at DESC,id);
CREATE FUNCTION merchant_api_key_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP='DELETE' THEN RAISE EXCEPTION 'Immutable API key evidence' USING ERRCODE='23514'; END IF;
  IF (to_jsonb(NEW)-ARRAY['revoked_at','last_used_at','version','replaced_by','rate_window','rate_count'])
    IS DISTINCT FROM (to_jsonb(OLD)-ARRAY['revoked_at','last_used_at','version','replaced_by','rate_window','rate_count'])
    OR NEW.version<OLD.version OR (OLD.revoked_at IS NOT NULL AND NEW.revoked_at IS DISTINCT FROM OLD.revoked_at)
    OR (OLD.replaced_by IS NOT NULL AND NEW.replaced_by IS DISTINCT FROM OLD.replaced_by)
    THEN RAISE EXCEPTION 'Immutable API key evidence' USING ERRCODE='23514'; END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER merchant_api_key_immutable BEFORE UPDATE OR DELETE ON merchant_api_keys
  FOR EACH ROW EXECUTE FUNCTION merchant_api_key_immutable();
ALTER TABLE merchant_api_keys ENABLE ROW LEVEL SECURITY;
ALTER TABLE merchant_api_keys FORCE ROW LEVEL SECURITY;
-- No runtime SELECT on the table: even metadata readers cannot retrieve secret hashes.
CREATE VIEW merchant_api_key_metadata WITH (security_barrier=true) AS
SELECT id,organization_id,environment,label,public_prefix,scopes,created_by,created_at,expires_at,
  revoked_at,last_used_at,version,replaced_by FROM merchant_api_keys k
WHERE current_setting('app.actor_kind',true)='USER' AND tenant_allowed(k.organization_id,k.environment,'org:api_key:read');
GRANT SELECT ON merchant_api_key_metadata TO app_user;

CREATE FUNCTION merchant_api_key_manager() RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid:=NULLIF(current_setting('app.organization_id',true),'')::uuid;member public.organization_memberships;
BEGIN
  PERFORM 1 FROM public.organizations o WHERE o.id=org AND o.status='ACTIVE' FOR SHARE;
  IF NOT FOUND OR current_setting('app.actor_kind',true) IS DISTINCT FROM 'USER'
    OR current_setting('app.environment',true) IS DISTINCT FROM 'SANDBOX'
    OR public.tenant_allowed(org,'SANDBOX','org:api_key:write') IS NOT TRUE THEN
    RAISE EXCEPTION 'API key management denied' USING ERRCODE='42501'; END IF;
  SELECT m.* INTO member FROM public.organization_memberships m JOIN public.users u ON u.id=m.user_id
    WHERE m.organization_id=org AND m.user_id=public.execution_user() AND m.status='ACTIVE'
      AND m.role IN ('OWNER','ADMIN','DEVELOPER') AND u.status='ACTIVE' AND u.email_verified_at IS NOT NULL
      AND m.version=NULLIF(current_setting('app.authorization_version',true),'')::bigint
      AND u.auth_version=NULLIF(current_setting('app.authentication_version',true),'')::bigint FOR SHARE OF m,u;
  IF NOT FOUND THEN RAISE EXCEPTION 'Current key manager required' USING ERRCODE='42501'; END IF;
  RETURN org;
END $$;

CREATE FUNCTION merchant_api_key_issue(key_id uuid,key_label text,prefix text,hash text,key_scopes text[],expires timestamptz) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid;
BEGIN
  org:=public.merchant_api_key_manager();
  IF key_id IS NULL OR key_label IS NULL OR length(key_label) NOT BETWEEN 1 AND 100 OR btrim(key_label)=''
    OR prefix IS DISTINCT FROM 'psh_sbx_'||replace(key_id::text,'-','') OR hash IS NULL OR hash !~ '^[0-9a-f]{64}$'
    OR key_scopes IS NULL OR cardinality(key_scopes) NOT BETWEEN 1 AND 2
    OR array_position(key_scopes,NULL) IS NOT NULL
    OR NOT key_scopes <@ ARRAY['org:payment:read','org:refund:read']::text[]
    OR NOT key_scopes @> ARRAY['org:payment:read']::text[]
    OR expires IS NULL OR NOT isfinite(expires) OR expires<=clock_timestamp() OR expires>clock_timestamp()+interval '365 days'
    THEN RAISE EXCEPTION 'Invalid read-only API key policy' USING ERRCODE='22023'; END IF;
  INSERT INTO public.merchant_api_keys(id,organization_id,environment,label,public_prefix,secret_hash,scopes,created_by,expires_at)
    VALUES(key_id,org,'SANDBOX',key_label,prefix,hash,key_scopes,public.execution_user(),expires);
  INSERT INTO public.audit_log(id,scope_kind,scope_id,organization_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'ORGANIZATION',org,org,'SANDBOX',key_id,'MERCHANT_API_KEY_ISSUED','SUCCESS','USER',public.execution_user(),current_setting('app.correlation_id',true));
  RETURN key_id;
END $$;

CREATE FUNCTION merchant_api_key_revoke(key_id uuid) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid;key public.merchant_api_keys;
BEGIN
  org:=public.merchant_api_key_manager();
  SELECT * INTO key FROM public.merchant_api_keys k WHERE k.id=key_id AND k.organization_id=org AND k.environment='SANDBOX' FOR UPDATE;
  IF NOT FOUND THEN RETURN false; END IF;
  IF key.revoked_at IS NOT NULL THEN RETURN true; END IF;
  UPDATE public.merchant_api_keys SET revoked_at=clock_timestamp(),version=version+1 WHERE id=key.id;
  INSERT INTO public.audit_log(id,scope_kind,scope_id,organization_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'ORGANIZATION',org,org,'SANDBOX',key.id,'MERCHANT_API_KEY_REVOKED','SUCCESS','USER',public.execution_user(),current_setting('app.correlation_id',true));
  RETURN true;
END $$;

CREATE FUNCTION merchant_api_key_rotate(old_key uuid,new_key uuid,prefix text,hash text,expires timestamptz) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid;old public.merchant_api_keys;
BEGIN
  org:=public.merchant_api_key_manager();
  SELECT * INTO old FROM public.merchant_api_keys k WHERE k.id=old_key AND k.organization_id=org AND k.environment='SANDBOX' FOR UPDATE;
  IF NOT FOUND OR old.revoked_at IS NOT NULL OR old.expires_at<=clock_timestamp() THEN
    RAISE EXCEPTION 'Active API key required for rotation' USING ERRCODE='23505'; END IF;
  PERFORM public.merchant_api_key_issue(new_key,old.label,prefix,hash,old.scopes,expires);
  UPDATE public.merchant_api_keys SET revoked_at=clock_timestamp(),replaced_by=new_key,version=version+1 WHERE id=old.id;
  INSERT INTO public.audit_log(id,scope_kind,scope_id,organization_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'ORGANIZATION',org,org,'SANDBOX',old.id,'MERCHANT_API_KEY_ROTATED','SUCCESS','USER',public.execution_user(),current_setting('app.correlation_id',true));
  RETURN new_key;
END $$;

-- Exact bearer lookup in an otherwise empty authentication transaction. No key/hash enumeration.
CREATE FUNCTION merchant_api_key_authenticate(key_id uuid,provided_hash text,request_id text)
RETURNS TABLE(id uuid,organization_id uuid,environment text,scopes text[],version bigint)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE key public.merchant_api_keys;window_start timestamptz;counter integer;
BEGIN
  IF COALESCE(current_setting('app.actor_kind',true),'')<>'' OR provided_hash IS NULL OR provided_hash !~ '^[0-9a-f]{64}$'
    OR request_id IS NULL OR length(request_id)>128 OR btrim(request_id)='' THEN RETURN; END IF;
  SELECT * INTO key FROM public.merchant_api_keys k WHERE k.id=key_id AND k.secret_hash=provided_hash;
  IF NOT FOUND THEN RETURN; END IF;
  -- Same org -> key lock order as lifecycle commands; recheck after waiting.
  PERFORM 1 FROM public.organizations o WHERE o.id=key.organization_id AND o.status='ACTIVE' FOR SHARE;
  IF NOT FOUND THEN RETURN; END IF;
  SELECT * INTO key FROM public.merchant_api_keys k WHERE k.id=key_id AND k.secret_hash=provided_hash FOR UPDATE;
  IF NOT FOUND OR key.revoked_at IS NOT NULL OR key.expires_at<=clock_timestamp() OR key.environment<>'SANDBOX' THEN RETURN; END IF;
  window_start:=date_trunc('minute',clock_timestamp());
  counter:=CASE WHEN key.rate_window IS DISTINCT FROM window_start THEN 0 ELSE key.rate_count END;
  IF counter>=120 THEN RAISE EXCEPTION 'API_KEY_RATE_LIMITED' USING ERRCODE='P0001'; END IF;
  UPDATE public.merchant_api_keys k SET last_used_at=clock_timestamp(),rate_window=window_start,rate_count=counter+1 WHERE k.id=key.id;
  INSERT INTO public.audit_log(id,scope_kind,scope_id,organization_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'ORGANIZATION',key.organization_id,key.organization_id,key.environment,key.id,
      'MERCHANT_API_KEY_USED','AUTHENTICATED','API_KEY',key.id,request_id);
  RETURN QUERY SELECT key.id,key.organization_id,key.environment::text,key.scopes,key.version;
END $$;

-- Keep the original function OID: all existing policies must see the new actor branch.
CREATE OR REPLACE FUNCTION tenant_allowed(org uuid, env text, permission text) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT current_setting('app.scope',true)='ORGANIZATION'
    AND org=NULLIF(current_setting('app.organization_id',true),'')::uuid AND env=current_setting('app.environment',true)
    AND public.execution_permissions() ? permission AND (
      (public.execution_identity_valid() AND EXISTS(
        SELECT 1 FROM public.organization_memberships m JOIN public.users u ON u.id=m.user_id JOIN public.organizations o ON o.id=m.organization_id
        WHERE m.organization_id=org AND m.user_id=public.execution_user() AND m.status='ACTIVE'
          AND m.version=NULLIF(current_setting('app.authorization_version',true),'')::bigint
          AND u.email_verified_at IS NOT NULL AND o.status='ACTIVE'))
      OR (current_setting('app.actor_kind',true)='SERVICE' AND EXISTS(
        SELECT 1 FROM public.service_grants g WHERE g.id=NULLIF(current_setting('app.service_grant_id',true),'')::uuid
          AND g.scope_kind='ORGANIZATION' AND g.organization_id=org AND g.environment=env
          AND g.service_id=NULLIF(current_setting('app.actor_id',true),'')::uuid
          AND g.version=NULLIF(current_setting('app.authorization_version',true),'')::bigint
          AND g.revoked_at IS NULL AND g.expires_at>statement_timestamp() AND permission=ANY(g.permissions)
          AND EXISTS(SELECT 1 FROM public.organizations o WHERE o.id=org AND o.status='ACTIVE')))
      OR (current_setting('app.actor_kind',true)='API_KEY' AND env='SANDBOX'
        AND permission IN ('org:payment:read','org:refund:read') AND EXISTS(
          SELECT 1 FROM public.merchant_api_keys k JOIN public.organizations o ON o.id=k.organization_id
          WHERE k.id=NULLIF(current_setting('app.actor_id',true),'')::uuid AND k.organization_id=org AND k.environment=env
            AND k.version=NULLIF(current_setting('app.authorization_version',true),'')::bigint
            AND k.revoked_at IS NULL AND k.expires_at>clock_timestamp() AND o.status='ACTIVE' AND permission=ANY(k.scopes))))
$$;
REVOKE ALL ON FUNCTION merchant_api_key_immutable(),merchant_api_key_manager(),merchant_api_key_issue(uuid,text,text,text,text[],timestamptz),
  merchant_api_key_revoke(uuid),merchant_api_key_rotate(uuid,uuid,text,text,timestamptz),merchant_api_key_authenticate(uuid,text,text)
  FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION merchant_api_key_issue(uuid,text,text,text,text[],timestamptz),merchant_api_key_revoke(uuid),
  merchant_api_key_rotate(uuid,uuid,text,text,timestamptz),merchant_api_key_authenticate(uuid,text,text) TO app_user;
