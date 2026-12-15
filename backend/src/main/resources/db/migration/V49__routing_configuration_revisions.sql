-- A generation also advances on legacy rule CRUD so older drafts cannot overwrite it.
CREATE TABLE routing_generations (
  organization_id uuid NOT NULL REFERENCES organizations(id), environment varchar(8) NOT NULL,
  generation uuid NOT NULL, PRIMARY KEY (organization_id,environment)
);
CREATE TABLE routing_revisions (
  id uuid PRIMARY KEY, organization_id uuid NOT NULL REFERENCES organizations(id),
  environment varchar(8) NOT NULL, base_generation uuid NOT NULL,
  before_rules jsonb NOT NULL, proposed_rules jsonb NOT NULL,
  created_at timestamptz NOT NULL DEFAULT clock_timestamp(), published_at timestamptz
);
ALTER TABLE routing_revisions ENABLE ROW LEVEL SECURITY;
ALTER TABLE routing_revisions FORCE ROW LEVEL SECURITY;
CREATE POLICY routing_revision_read ON routing_revisions FOR SELECT
  USING (tenant_allowed(organization_id,environment,'org:routing:read'));
REVOKE ALL ON routing_generations,routing_revisions FROM PUBLIC,app_user,app_worker;
GRANT SELECT ON routing_revisions TO app_user;

CREATE FUNCTION routing_generation(org uuid,env text) RETURNS uuid
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT COALESCE((SELECT generation FROM public.routing_generations
    WHERE organization_id=org AND environment=env),'00000000-0000-0000-0000-000000000000'::uuid)
$$;

CREATE FUNCTION routing_write_lock(org uuid,env text) RETURNS void
LANGUAGE sql VOLATILE SET search_path=pg_catalog,public AS $$
  SELECT pg_advisory_xact_lock(hashtextextended(org::text||'/'||env,49))
$$;

CREATE FUNCTION routing_rule_generation() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid; env text;
BEGIN
  IF TG_OP='DELETE' THEN org:=OLD.organization_id; env:=OLD.environment;
  ELSE org:=NEW.organization_id; env:=NEW.environment; END IF;
  PERFORM public.routing_write_lock(org,env);
  INSERT INTO public.routing_generations VALUES(org,env,gen_random_uuid())
    ON CONFLICT(organization_id,environment) DO UPDATE SET generation=excluded.generation;
  RETURN NULL;
END $$;
CREATE TRIGGER advance_routing_generation AFTER INSERT OR UPDATE OR DELETE ON routing_rules
  FOR EACH ROW EXECUTE FUNCTION routing_rule_generation();

CREATE FUNCTION save_routing_draft(org uuid,env text,edits jsonb) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE draft uuid:=gen_random_uuid(); previous jsonb; proposed jsonb; matched integer;
BEGIN
  IF public.tenant_allowed(org,env,'org:routing:write') IS NOT TRUE THEN
    RAISE insufficient_privilege; END IF;
  IF jsonb_typeof(edits) IS DISTINCT FROM 'array' THEN RETURN NULL; END IF;
  IF jsonb_array_length(edits) NOT BETWEEN 1 AND 200 THEN RETURN NULL; END IF;
  PERFORM public.routing_write_lock(org,env);
  IF EXISTS (SELECT 1 FROM jsonb_to_recordset(edits) e(id uuid,priority integer,enabled boolean)
    GROUP BY id HAVING count(*)>1 OR bool_or(priority IS NULL OR priority<0 OR enabled IS NULL))
    THEN RETURN NULL; END IF;
  SELECT jsonb_agg(jsonb_build_object('id',r.id,'binding',r.merchant_provider_account_id,
      'method',r.method,'currency',r.currency,'priority',r.priority,'enabled',r.enabled) ORDER BY r.id),
    jsonb_agg(jsonb_build_object('id',r.id,'binding',r.merchant_provider_account_id,'method',r.method,
      'currency',r.currency,'priority',COALESCE(e.priority,r.priority),'enabled',COALESCE(e.enabled,r.enabled)) ORDER BY r.id),
    count(e.id) INTO previous,proposed,matched
  FROM public.routing_rules r LEFT JOIN jsonb_to_recordset(edits) e(id uuid,priority integer,enabled boolean) ON e.id=r.id
  WHERE r.organization_id=org AND r.environment=env;
  IF matched<>jsonb_array_length(edits) OR previous=proposed THEN RETURN NULL; END IF;
  INSERT INTO public.routing_revisions(id,organization_id,environment,base_generation,before_rules,proposed_rules)
    VALUES(draft,org,env,public.routing_generation(org,env),previous,proposed);
  RETURN draft;
END $$;

CREATE FUNCTION apply_routing_revision(org uuid,env text,revision uuid,undo boolean) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE v public.routing_revisions; target uuid; desired jsonb; current_id uuid;
BEGIN
  IF public.tenant_allowed(org,env,'org:routing:write') IS NOT TRUE THEN RAISE insufficient_privilege; END IF;
  PERFORM public.routing_write_lock(org,env);
  SELECT * INTO v FROM public.routing_revisions WHERE id=revision AND organization_id=org AND environment=env;
  IF NOT FOUND THEN RETURN NULL; END IF;
  current_id:=public.routing_generation(org,env);
  IF undo THEN
    IF v.published_at IS NULL OR current_id<>v.id THEN RETURN NULL; END IF;
    target:=gen_random_uuid(); desired:=v.before_rules;
    INSERT INTO public.routing_revisions(id,organization_id,environment,base_generation,before_rules,proposed_rules,published_at)
      VALUES(target,org,env,current_id,v.proposed_rules,desired,clock_timestamp());
  ELSE
    IF v.published_at IS NOT NULL OR current_id<>v.base_generation THEN RETURN NULL; END IF;
    target:=v.id; desired:=v.proposed_rules;
    UPDATE public.routing_revisions SET published_at=clock_timestamp() WHERE id=target;
  END IF;
  UPDATE public.routing_rules r SET priority=e.priority,enabled=e.enabled,version=r.version+1
    FROM jsonb_to_recordset(desired) e(id uuid,priority integer,enabled boolean)
    WHERE r.organization_id=org AND r.environment=env AND r.id=e.id
      AND (r.priority,r.enabled) IS DISTINCT FROM (e.priority,e.enabled);
  UPDATE public.routing_generations SET generation=target WHERE organization_id=org AND environment=env;
  RETURN target;
END $$;

-- Pin primary, fallback and generation to the same rule configuration during admission.
CREATE OR REPLACE FUNCTION merchant_payment_create(value numeric,ccy text,payment_method text,merchant_ref text,command_key text,binding uuid DEFAULT NULL) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE k public.merchant_api_keys; previous public.merchant_payment_commands; o public.payment_operations;
  b public.merchant_provider_accounts; policy public.merchant_execution_policies; g public.service_grants;
  selected uuid; rule_snapshot jsonb; pay uuid; request_hash text; fingerprint text; digits integer; deadline timestamptz; timeout_ms integer:=5000;
BEGIN
  k:=public.merchant_command_key('org:payment:create');
  PERFORM pg_advisory_xact_lock_shared(hashtextextended(k.organization_id::text||'/'||k.environment,49));
  IF value IS NULL OR value<=0 OR value>999999999999999.9999 OR value::text IN ('NaN','Infinity','-Infinity')
    OR command_key IS NULL OR command_key !~ '^[A-Za-z0-9._:-]{1,200}$'
    OR payment_method IS NULL OR payment_method !~ '^[A-Z][A-Z0-9_]{0,39}$'
    OR merchant_ref IS NULL OR length(merchant_ref) NOT BETWEEN 1 AND 200 OR btrim(merchant_ref)=''
    THEN RAISE EXCEPTION 'Invalid merchant payment' USING ERRCODE='22023'; END IF;
  SELECT minor_units INTO digits FROM public.ledger_currencies WHERE currency=ccy;
  IF digits IS NULL OR value<>round(value,digits) THEN RAISE EXCEPTION 'Invalid merchant money' USING ERRCODE='22023'; END IF;
  request_hash:=encode(sha256(public.payment_hash_field('merchant:payment:v1')||public.payment_hash_field(round(value,digits)::text)||
    public.payment_hash_field(ccy)||public.payment_hash_field(payment_method)||public.payment_hash_field(merchant_ref)||public.payment_hash_field(binding::text)),'hex');
  PERFORM pg_advisory_xact_lock(hashtextextended(k.organization_id::text||'/'||k.environment||'/'||command_key,0));
  PERFORM pg_advisory_xact_lock(hashtextextended(k.organization_id::text||'/'||k.environment||'/merchant/'||command_key,21));
  SELECT * INTO previous FROM public.merchant_payment_commands WHERE organization_id=k.organization_id AND environment=k.environment AND merchant_payment_commands.command_key=merchant_payment_create.command_key;
  IF FOUND THEN
    IF previous.request_hash<>request_hash THEN RAISE EXCEPTION 'Merchant idempotency conflict' USING ERRCODE='23505'; END IF;
    RETURN previous.payment_id;
  END IF;
  -- Serializes merchant-reference aliases before selecting a new routing/policy snapshot.
  PERFORM pg_advisory_xact_lock(hashtextextended(k.organization_id::text||'/'||k.environment||'/ref/'||merchant_ref,1));
  SELECT * INTO o FROM public.payment_operations WHERE organization_id=k.organization_id AND environment=k.environment AND merchant_reference=merchant_ref;
  IF FOUND THEN
    selected:=COALESCE(binding,(o.routing_snapshot->>'bindingId')::uuid,o.merchant_provider_account_id);
    deadline:=o.business_deadline;timeout_ms:=o.http_timeout_ms;
  ELSE
    selected:=binding;deadline:=clock_timestamp()+interval '24 hours';
    IF selected IS NULL THEN
      SELECT r.merchant_provider_account_id,
        jsonb_build_object('selection','PRIORITY_RULE','ruleId',r.id,'ruleVersion',r.version,'priority',r.priority,
          'configurationVersion',public.routing_generation(k.organization_id,k.environment))
      INTO selected,rule_snapshot
      FROM public.routing_rules r
        CROSS JOIN LATERAL public.provider_binding_eligibility(r.merchant_provider_account_id,'SALE',payment_method,ccy,value) eligible
        WHERE r.organization_id=k.organization_id AND r.environment=k.environment AND r.method=payment_method AND r.currency=ccy
          AND r.enabled AND eligible.eligible ORDER BY r.priority,r.id LIMIT 1 FOR SHARE OF r;
    END IF;
  END IF;
  SELECT * INTO b FROM public.merchant_provider_accounts WHERE id=selected AND organization_id=k.organization_id AND environment=k.environment FOR SHARE;
  IF NOT FOUND THEN RAISE EXCEPTION 'No eligible merchant route' USING ERRCODE='22023'; END IF;
  SELECT * INTO policy FROM public.merchant_execution_policies WHERE organization_id=k.organization_id AND environment=k.environment AND platform_entity_id=b.platform_entity_id FOR SHARE;
  IF NOT FOUND THEN RAISE EXCEPTION 'Merchant execution not provisioned' USING ERRCODE='55000'; END IF;
  SELECT * INTO g FROM public.service_grants WHERE id=policy.service_grant_id FOR SHARE;
  IF NOT FOUND OR g.scope_kind<>'PLATFORM' OR g.platform_entity_id<>b.platform_entity_id OR g.environment<>k.environment
    OR g.revoked_at IS NOT NULL OR g.expires_at<=clock_timestamp() OR NOT EXISTS(SELECT 1 FROM public.worker_assignments WHERE service_id=g.service_id AND login_role='app_worker')
    THEN RAISE EXCEPTION 'Merchant execution unavailable' USING ERRCODE='55000'; END IF;
  fingerprint:=encode(sha256(public.payment_hash_field('payment:create:v1')||public.payment_hash_field(k.organization_id::text)||
    public.payment_hash_field(k.environment)||public.payment_hash_field(selected::text)||public.payment_hash_field(ccy)||
    public.payment_hash_field(round(value,digits)::text)||public.payment_hash_field(payment_method)||public.payment_hash_field(merchant_ref)),'hex');
  pay:=public.payment_submit_with_route(selected,value,ccy,payment_method,merchant_ref,command_key,fingerprint,deadline,timeout_ms,g.id,rule_snapshot);
  INSERT INTO public.merchant_payment_commands VALUES(k.organization_id,k.environment,command_key,request_hash,pay);
  RETURN pay;
END $$;
CREATE FUNCTION lock_routing_rule_write() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
  PERFORM public.routing_write_lock(NULLIF(current_setting('app.organization_id',true),'')::uuid,
    current_setting('app.environment',true));
  RETURN NULL;
END $$;
CREATE TRIGGER lock_routing_rule_write BEFORE INSERT OR UPDATE OR DELETE ON routing_rules
  FOR EACH STATEMENT EXECUTE FUNCTION lock_routing_rule_write();

REVOKE ALL ON FUNCTION routing_generation(uuid,text),routing_write_lock(uuid,text),routing_rule_generation(),
  lock_routing_rule_write(),save_routing_draft(uuid,text,jsonb),apply_routing_revision(uuid,text,uuid,boolean)
  FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION save_routing_draft(uuid,text,jsonb),apply_routing_revision(uuid,text,uuid,boolean)
  TO app_user;
ALTER TABLE routing_generations ENABLE ROW LEVEL SECURITY;
ALTER TABLE routing_generations FORCE ROW LEVEL SECURITY;
CREATE POLICY routing_generation_read ON routing_generations FOR SELECT
  USING (tenant_allowed(organization_id,environment,'org:routing:read'));
GRANT SELECT ON routing_generations TO app_user;
