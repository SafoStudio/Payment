ALTER TABLE provider_accounts ADD COLUMN status_enabled boolean NOT NULL DEFAULT true;
ALTER TABLE merchant_provider_accounts ADD COLUMN status_enabled boolean NOT NULL DEFAULT true;
ALTER TABLE merchant_provider_accounts ADD COLUMN external_account_holder_ref varchar(255);
ALTER TABLE merchant_provider_accounts ADD COLUMN external_balance_ref varchar(255);

CREATE TABLE provider_account_capabilities (
  platform_entity_id uuid NOT NULL, environment varchar(8) NOT NULL, provider_account_id uuid NOT NULL,
  method varchar(40) NOT NULL CHECK(method ~ '^[A-Z_]{1,40}$'),
  currency varchar(3) NOT NULL CHECK(currency ~ '^[A-Z]{3}$'),
  sales_enabled boolean NOT NULL, refunds_enabled boolean NOT NULL, status_enabled boolean NOT NULL,
  min_amount numeric(19,4) NOT NULL CHECK(min_amount>0),
  max_amount numeric(19,4) NOT NULL CHECK(max_amount>=min_amount),
  PRIMARY KEY(platform_entity_id,environment,provider_account_id,method,currency),
  FOREIGN KEY(platform_entity_id,environment,provider_account_id)
    REFERENCES provider_accounts(platform_entity_id,environment,id)
);
CREATE TABLE merchant_provider_capabilities (
  organization_id uuid NOT NULL, environment varchar(8) NOT NULL, merchant_provider_account_id uuid NOT NULL,
  method varchar(40) NOT NULL CHECK(method ~ '^[A-Z_]{1,40}$'),
  currency varchar(3) NOT NULL CHECK(currency ~ '^[A-Z]{3}$'),
  sales_enabled boolean NOT NULL, refunds_enabled boolean NOT NULL, status_enabled boolean NOT NULL,
  PRIMARY KEY(organization_id,environment,merchant_provider_account_id,method,currency),
  FOREIGN KEY(organization_id,environment,merchant_provider_account_id)
    REFERENCES merchant_provider_accounts(organization_id,environment,id)
);
CREATE TABLE provider_connection_requests (
  id uuid PRIMARY KEY, organization_id uuid NOT NULL REFERENCES organizations(id),
  platform_entity_id uuid NOT NULL REFERENCES platform_entities(id),
  environment varchar(8) NOT NULL CHECK(environment IN ('SANDBOX','LIVE')),
  provider_id uuid NOT NULL REFERENCES providers(id),
  status varchar(16) NOT NULL DEFAULT 'REQUESTED' CHECK(status IN ('REQUESTED','BOUND')),
  binding_id uuid, version bigint NOT NULL DEFAULT 0, created_at timestamptz NOT NULL DEFAULT now(),
  CHECK((status='REQUESTED' AND binding_id IS NULL) OR (status='BOUND' AND binding_id IS NOT NULL)),
  FOREIGN KEY(organization_id,environment,binding_id) REFERENCES merchant_provider_accounts(organization_id,environment,id)
);
CREATE UNIQUE INDEX ix_connection_request_open ON provider_connection_requests(organization_id,environment,provider_id)
  WHERE status='REQUESTED';

-- Immutable operation ownership, even when an operator later changes eligibility.
CREATE FUNCTION immutable_provider_binding() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF (NEW.organization_id,NEW.environment,NEW.platform_entity_id,NEW.provider_account_id)
      IS DISTINCT FROM (OLD.organization_id,OLD.environment,OLD.platform_entity_id,OLD.provider_account_id)
    THEN RAISE EXCEPTION 'Immutable provider binding' USING ERRCODE='23514'; END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER binding_immutable BEFORE UPDATE ON merchant_provider_accounts
  FOR EACH ROW EXECUTE FUNCTION immutable_provider_binding();
CREATE FUNCTION immutable_payment_provider() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF (NEW.organization_id,NEW.environment,NEW.merchant_provider_account_id,NEW.platform_entity_id,NEW.provider_account_id,NEW.currency)
      IS DISTINCT FROM (OLD.organization_id,OLD.environment,OLD.merchant_provider_account_id,OLD.platform_entity_id,OLD.provider_account_id,OLD.currency)
    THEN RAISE EXCEPTION 'Immutable operation provider' USING ERRCODE='23514'; END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER payment_provider_immutable BEFORE UPDATE ON payments FOR EACH ROW EXECUTE FUNCTION immutable_payment_provider();
CREATE TRIGGER refund_provider_immutable BEFORE UPDATE ON refunds FOR EACH ROW EXECUTE FUNCTION immutable_payment_provider();

CREATE OR REPLACE FUNCTION platform_allowed(entity uuid, env text, permission text) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT current_setting('app.scope',true)='PLATFORM'
    AND entity=NULLIF(current_setting('app.platform_entity_id',true),'')::uuid
    AND env=current_setting('app.environment',true) AND public.execution_permissions() ? permission
    AND (
      (public.execution_identity_valid() AND EXISTS (
        SELECT 1 FROM public.platform_user_roles r WHERE r.user_id=public.execution_user() AND (
          (r.role='PLATFORM_ADMIN' AND permission IN ('platform:catalog:manage','platform:provider_account:read',
            'platform:provider_account:manage','platform:provider_secret:manage')) OR
          (r.role='PLATFORM_RISK' AND permission IN ('platform:verification:review','platform:risk:read','platform:provider_account:read')) OR
          (r.role='PLATFORM_FINANCE' AND permission IN ('platform:treasury:read','platform:reconciliation:read','platform:provider_account:read')))))
      OR (current_setting('app.actor_kind',true)='SERVICE' AND EXISTS (
        SELECT 1 FROM public.service_grants g WHERE g.id=NULLIF(current_setting('app.service_grant_id',true),'')::uuid
          AND g.scope_kind='PLATFORM' AND g.platform_entity_id=entity AND g.environment=env
          AND g.service_id=NULLIF(current_setting('app.actor_id',true),'')::uuid
          AND g.version=NULLIF(current_setting('app.authorization_version',true),'')::bigint
          AND g.revoked_at IS NULL AND g.expires_at>statement_timestamp() AND permission=ANY(g.permissions)))
    )
$$;
DROP POLICY account_read ON provider_accounts;
DROP POLICY account_insert ON provider_accounts;
DROP POLICY account_update ON provider_accounts;
CREATE POLICY account_read ON provider_accounts FOR SELECT USING (
  platform_allowed(platform_entity_id,environment,'platform:provider_account:read'));
CREATE POLICY account_insert ON provider_accounts FOR INSERT WITH CHECK (
  platform_allowed(platform_entity_id,environment,'platform:provider_account:manage'));
CREATE POLICY account_update ON provider_accounts FOR UPDATE USING (
  platform_allowed(platform_entity_id,environment,'platform:provider_account:manage')) WITH CHECK (
  platform_allowed(platform_entity_id,environment,'platform:provider_account:manage'));
GRANT UPDATE(status_enabled) ON provider_accounts TO app_user;
GRANT UPDATE(status_enabled,external_merchant_ref,external_account_holder_ref,external_balance_ref) ON merchant_provider_accounts TO app_user;
CREATE POLICY catalog_insert ON providers FOR INSERT WITH CHECK (
  platform_allowed(NULLIF(current_setting('app.platform_entity_id',true),'')::uuid,current_setting('app.environment',true),'platform:catalog:manage'));
GRANT INSERT ON providers TO app_user;

ALTER TABLE provider_account_capabilities ENABLE ROW LEVEL SECURITY;
ALTER TABLE provider_account_capabilities FORCE ROW LEVEL SECURITY;
ALTER TABLE merchant_provider_capabilities ENABLE ROW LEVEL SECURITY;
ALTER TABLE merchant_provider_capabilities FORCE ROW LEVEL SECURITY;
ALTER TABLE provider_connection_requests ENABLE ROW LEVEL SECURITY;
ALTER TABLE provider_connection_requests FORCE ROW LEVEL SECURITY;
CREATE POLICY root_cap_read ON provider_account_capabilities FOR SELECT USING (
  platform_allowed(platform_entity_id,environment,'platform:provider_account:read'));
CREATE POLICY root_cap_insert ON provider_account_capabilities FOR INSERT WITH CHECK (
  platform_allowed(platform_entity_id,environment,'platform:provider_account:manage'));
CREATE POLICY root_cap_update ON provider_account_capabilities FOR UPDATE USING (
  platform_allowed(platform_entity_id,environment,'platform:provider_account:manage')) WITH CHECK (
  platform_allowed(platform_entity_id,environment,'platform:provider_account:manage'));
GRANT SELECT,INSERT ON provider_account_capabilities TO app_user;
GRANT UPDATE(sales_enabled,refunds_enabled,status_enabled,min_amount,max_amount) ON provider_account_capabilities TO app_user;
CREATE FUNCTION binding_platform_allowed(binding uuid, permission text) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT EXISTS(SELECT 1 FROM public.merchant_provider_accounts b WHERE b.id=binding
    AND public.platform_allowed(b.platform_entity_id,b.environment,permission))
$$;
CREATE POLICY merchant_cap_read ON merchant_provider_capabilities FOR SELECT USING (
  tenant_allowed(organization_id,environment,'org:provider_connection:read')
  OR binding_platform_allowed(merchant_provider_account_id,'platform:verification:review'));
CREATE POLICY merchant_cap_insert ON merchant_provider_capabilities FOR INSERT WITH CHECK (
  binding_platform_allowed(merchant_provider_account_id,'platform:verification:review'));
CREATE POLICY merchant_cap_update ON merchant_provider_capabilities FOR UPDATE USING (
  binding_platform_allowed(merchant_provider_account_id,'platform:verification:review')) WITH CHECK (
  binding_platform_allowed(merchant_provider_account_id,'platform:verification:review'));
GRANT SELECT,INSERT ON merchant_provider_capabilities TO app_user;
GRANT UPDATE(sales_enabled,refunds_enabled,status_enabled) ON merchant_provider_capabilities TO app_user;
CREATE POLICY connection_read ON provider_connection_requests FOR SELECT USING (
  tenant_allowed(organization_id,environment,'org:provider_connection:read')
  OR platform_allowed(platform_entity_id,environment,'platform:verification:review'));
CREATE POLICY connection_insert ON provider_connection_requests FOR INSERT WITH CHECK (
  tenant_allowed(organization_id,environment,'org:provider_connection:request') AND status='REQUESTED' AND binding_id IS NULL);
GRANT SELECT,INSERT ON provider_connection_requests TO app_user;

-- Scoped provisioning commands avoid granting platform users general tenant writes.
CREATE FUNCTION bind_provider_request(request_id uuid, account_id uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE req public.provider_connection_requests; root public.provider_accounts; result uuid;
BEGIN
  SELECT * INTO req FROM public.provider_connection_requests r WHERE r.id=request_id FOR UPDATE;
  IF NOT FOUND OR NOT public.platform_allowed(req.platform_entity_id,req.environment,'platform:verification:review')
    THEN RAISE EXCEPTION 'Access denied' USING ERRCODE='42501'; END IF;
  IF req.status<>'REQUESTED' THEN RAISE EXCEPTION 'Stale request' USING ERRCODE='23514'; END IF;
  SELECT * INTO root FROM public.provider_accounts a WHERE a.id=account_id
    AND a.platform_entity_id=req.platform_entity_id AND a.environment=req.environment AND a.provider_id=req.provider_id FOR SHARE;
  IF NOT FOUND OR NOT EXISTS(SELECT 1 FROM public.organizations o WHERE o.id=req.organization_id AND o.status='ACTIVE')
    THEN RAISE EXCEPTION 'Unavailable account or organization' USING ERRCODE='23514'; END IF;
  result:=gen_random_uuid();
  INSERT INTO public.merchant_provider_accounts(id,organization_id,environment,platform_entity_id,provider_account_id)
    VALUES(result,req.organization_id,req.environment,req.platform_entity_id,root.id);
  UPDATE public.provider_connection_requests SET status='BOUND',binding_id=result,version=version+1 WHERE id=req.id;
  RETURN result;
END $$;

-- Tenant-safe projection. No root config, limits, pooled balance or credential values.
CREATE FUNCTION provider_binding_eligibility(binding uuid, operation text, method text, currency text, amount numeric)
RETURNS TABLE(binding_id uuid,account_id uuid,entity_id uuid,adapter_key text,eligible boolean)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT b.id,a.id,a.platform_entity_id,p.adapter_key::text,
    (NOT p.sandbox_only OR b.environment='SANDBOX') AND (p.adapter_key<>'mock' OR b.environment='SANDBOX')
    AND CASE operation
      WHEN 'SALE' THEN b.verification_status='VERIFIED' AND a.status='ACTIVE' AND a.sales_enabled AND b.sales_enabled
        AND rc.sales_enabled AND bc.sales_enabled AND amount BETWEEN rc.min_amount AND rc.max_amount
      WHEN 'REFUND' THEN a.refunds_enabled AND b.refunds_enabled AND rc.refunds_enabled AND bc.refunds_enabled
        AND amount>0 AND amount<=rc.max_amount
      WHEN 'STATUS' THEN a.status_enabled AND b.status_enabled AND rc.status_enabled AND bc.status_enabled
      ELSE false END
  FROM public.merchant_provider_accounts b
  JOIN public.provider_accounts a ON (a.platform_entity_id,a.environment,a.id)=(b.platform_entity_id,b.environment,b.provider_account_id)
  JOIN public.providers p ON p.id=a.provider_id
  JOIN public.provider_account_capabilities rc ON (rc.platform_entity_id,rc.environment,rc.provider_account_id)=(a.platform_entity_id,a.environment,a.id)
    AND rc.method=$3 AND rc.currency=$4
  JOIN public.merchant_provider_capabilities bc ON (bc.organization_id,bc.environment,bc.merchant_provider_account_id)=(b.organization_id,b.environment,b.id)
    AND bc.method=$3 AND bc.currency=$4
  WHERE b.id=binding AND CASE operation
    WHEN 'SALE' THEN public.tenant_allowed(b.organization_id,b.environment,'org:routing:read') OR public.tenant_allowed(b.organization_id,b.environment,'org:payment:create')
    WHEN 'REFUND' THEN public.tenant_allowed(b.organization_id,b.environment,'org:refund:request')
    WHEN 'STATUS' THEN public.tenant_allowed(b.organization_id,b.environment,'org:payment:read')
    ELSE false END
$$;

-- Exact credential commands: app_user has NO SELECT/DML grant on the table.
CREATE FUNCTION provider_binding_capabilities(binding uuid)
RETURNS TABLE(method varchar,currency varchar,adapter_key varchar,sales_enabled boolean,refunds_enabled boolean,status_enabled boolean)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT bc.method,bc.currency,p.adapter_key,
    COALESCE(a.status='ACTIVE' AND b.verification_status='VERIFIED' AND a.sales_enabled AND b.sales_enabled AND rc.sales_enabled AND bc.sales_enabled,false),
    COALESCE(a.refunds_enabled AND b.refunds_enabled AND rc.refunds_enabled AND bc.refunds_enabled,false),
    COALESCE(a.status_enabled AND b.status_enabled AND rc.status_enabled AND bc.status_enabled,false)
  FROM public.merchant_provider_accounts b JOIN public.provider_accounts a ON a.id=b.provider_account_id
  JOIN public.providers p ON p.id=a.provider_id
  JOIN public.merchant_provider_capabilities bc ON bc.merchant_provider_account_id=b.id
  LEFT JOIN public.provider_account_capabilities rc ON rc.provider_account_id=a.id AND rc.method=bc.method AND rc.currency=bc.currency
  WHERE b.id=binding AND (NOT p.sandbox_only OR b.environment='SANDBOX')
    AND (p.adapter_key<>'mock' OR b.environment='SANDBOX')
    AND (public.tenant_allowed(b.organization_id,b.environment,'org:provider_connection:read')
      OR public.platform_allowed(b.platform_entity_id,b.environment,'platform:verification:review'))
  ORDER BY bc.method,bc.currency
$$;

ALTER TABLE provider_credentials ADD COLUMN revoked_at timestamptz;
CREATE FUNCTION provider_secret_metadata(account uuid)
RETURNS TABLE(credential_key varchar,key_version integer,version bigint,revoked boolean)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT c.credential_key,c.key_version,c.version,c.revoked_at IS NOT NULL FROM public.provider_credentials c
  WHERE c.provider_account_id=account AND public.platform_allowed(c.platform_entity_id,c.environment,'platform:provider_secret:manage')
$$;
CREATE FUNCTION write_provider_secret(account uuid, name text, encrypted text, master_version integer, expected bigint, revoke boolean)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE root public.provider_accounts; changed integer;
BEGIN
  SELECT * INTO root FROM public.provider_accounts a WHERE a.id=account FOR UPDATE;
  IF NOT FOUND OR NOT public.platform_allowed(root.platform_entity_id,root.environment,'platform:provider_secret:manage')
    THEN RAISE EXCEPTION 'Access denied' USING ERRCODE='42501'; END IF;
  IF name IS NULL OR name !~ '^[a-z][a-z0-9_]{0,79}$' OR expected IS NULL OR revoke IS NULL
    OR (NOT revoke AND (encrypted IS NULL OR length(encrypted)<40 OR length(encrypted)>44000 OR master_version IS NULL OR master_version<1))
    THEN RAISE EXCEPTION 'Invalid secret command' USING ERRCODE='23514'; END IF;
  IF expected=-1 AND NOT revoke THEN
    INSERT INTO public.provider_credentials(platform_entity_id,environment,provider_account_id,credential_key,ciphertext,key_version)
      VALUES(root.platform_entity_id,root.environment,account,name,encrypted,master_version) ON CONFLICT DO NOTHING;
  ELSE
    UPDATE public.provider_credentials c SET ciphertext=CASE WHEN revoke THEN c.ciphertext ELSE encrypted END,
      key_version=CASE WHEN revoke THEN c.key_version ELSE master_version END,version=c.version+1,
      revoked_at=CASE WHEN revoke THEN now() ELSE NULL END,updated_at=now()
      WHERE c.provider_account_id=account AND c.credential_key=name AND c.version=expected;
  END IF;
  GET DIAGNOSTICS changed=ROW_COUNT;
  IF changed=1 THEN
    INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
      VALUES(gen_random_uuid(),'PLATFORM',root.platform_entity_id,root.platform_entity_id,root.environment,account,
        CASE WHEN revoke THEN 'PROVIDER_SECRET_REVOKED' ELSE 'PROVIDER_SECRET_ROTATED' END,
        'SUCCESS;key=' || name || ';revision=' || (expected+1)::text,
        current_setting('app.actor_kind'),NULLIF(current_setting('app.actor_id'),'')::uuid,current_setting('app.correlation_id'));
  END IF;
  RETURN changed=1;
END $$;
-- Ciphertext extraction is restricted to re-encryption operators or a dedicated SERVICE execution grant.
CREATE FUNCTION provider_secret_ciphertexts(account uuid, for_execution boolean)
RETURNS TABLE(credential_key varchar,ciphertext text,key_version integer,version bigint)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT c.credential_key,c.ciphertext,c.key_version,c.version FROM public.provider_credentials c
  WHERE c.provider_account_id=account AND c.revoked_at IS NULL AND (
    (NOT for_execution AND public.platform_allowed(c.platform_entity_id,c.environment,'platform:provider_secret:manage')) OR
    (for_execution AND current_setting('app.actor_kind',true)='SERVICE'
      AND public.platform_allowed(c.platform_entity_id,c.environment,'platform:provider_secret:execute')))
$$;

-- Audit writes for provider configuration/verification, without granting treasury powers.
CREATE POLICY provider_audit_insert ON audit_log FOR INSERT WITH CHECK (
  scope_kind='PLATFORM' AND actor_id=NULLIF(current_setting('app.actor_id',true),'')::uuid
  AND actor_kind=current_setting('app.actor_kind',true) AND (
    platform_allowed(scope_id,environment,'platform:provider_account:manage')
    OR platform_allowed(scope_id,environment,'platform:verification:review')
    OR platform_allowed(scope_id,environment,'platform:provider_secret:manage')
    OR platform_allowed(scope_id,environment,'platform:provider_secret:execute')));

REVOKE ALL ON FUNCTION binding_platform_allowed(uuid,text),bind_provider_request(uuid,uuid),
  provider_binding_eligibility(uuid,text,text,text,numeric),provider_secret_metadata(uuid),
  write_provider_secret(uuid,text,text,integer,bigint,boolean),provider_secret_ciphertexts(uuid,boolean) FROM PUBLIC;
REVOKE ALL ON FUNCTION provider_binding_capabilities(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION binding_platform_allowed(uuid,text),bind_provider_request(uuid,uuid),
  provider_binding_eligibility(uuid,text,text,text,numeric),provider_secret_metadata(uuid),
  write_provider_secret(uuid,text,text,integer,bigint,boolean),provider_secret_ciphertexts(uuid,boolean) TO app_user;
GRANT EXECUTE ON FUNCTION provider_binding_capabilities(uuid) TO app_user;
