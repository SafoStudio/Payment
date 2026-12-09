-- Persist the selected routing rule with the original payment operation.
CREATE FUNCTION payment_submit_with_route(binding uuid,value numeric,ccy text,payment_method text,merchant_ref text,
  command_key text,fingerprint text,deadline timestamptz,timeout_ms integer,worker_grant uuid,rule_snapshot jsonb) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid:=NULLIF(current_setting('app.organization_id',true),'')::uuid; env text:=current_setting('app.environment',true);
  receipt public.payment_command_receipts; op public.payment_operations; b public.merchant_provider_accounts;
  g public.service_grants; route record; digits integer; actual_hash text; pay uuid; operation uuid; task uuid;
BEGIN
  IF public.tenant_allowed(org,env,'org:payment:create') IS NOT TRUE
    THEN RAISE EXCEPTION 'Payment create denied' USING ERRCODE='42501'; END IF;
  IF current_setting('app.actor_kind',true)='API_KEY' THEN
    PERFORM public.merchant_command_key('org:payment:create');
    IF NOT EXISTS(SELECT 1 FROM public.merchant_execution_policies policy JOIN public.merchant_provider_accounts policy_binding ON policy_binding.platform_entity_id=policy.platform_entity_id
      WHERE policy.organization_id=org AND policy.environment=env AND policy_binding.id=binding AND policy_binding.organization_id=org AND policy_binding.environment=env AND policy.service_grant_id=worker_grant) THEN
      RAISE EXCEPTION 'Unprovisioned machine worker policy' USING ERRCODE='42501'; END IF;
  END IF;
  IF command_key IS NULL OR length(command_key) NOT BETWEEN 1 AND 200 OR btrim(command_key)=''
    OR payment_method IS NULL OR payment_method !~ '^[A-Z][A-Z0-9_]{0,39}$'
    OR (merchant_ref IS NOT NULL AND (btrim(merchant_ref)='' OR length(merchant_ref)>200))
    OR value IS NULL OR value<=0 OR value>999999999999999.9999 OR value::text IN ('NaN','Infinity','-Infinity')
    OR deadline IS NULL OR NOT isfinite(deadline) OR timeout_ms IS NULL OR timeout_ms NOT BETWEEN 100 AND 120000
    THEN RAISE EXCEPTION 'Invalid payment command' USING ERRCODE='22023'; END IF;
  SELECT minor_units INTO digits FROM public.ledger_currencies WHERE currency=ccy;
  IF digits IS NULL OR round(value,digits)<>value THEN RAISE EXCEPTION 'Invalid payment currency/precision' USING ERRCODE='22023'; END IF;
  actual_hash:=encode(sha256(public.payment_hash_field('payment:create:v1')||public.payment_hash_field(org::text)||
    public.payment_hash_field(env)||public.payment_hash_field(binding::text)||public.payment_hash_field(ccy)||
    public.payment_hash_field(round(value,digits)::text)||public.payment_hash_field(payment_method)||public.payment_hash_field(merchant_ref)),'hex');
  IF fingerprint IS DISTINCT FROM actual_hash THEN RAISE EXCEPTION 'Invalid canonical fingerprint' USING ERRCODE='22023'; END IF;
  -- Serialize both same-key requests and permanent merchant-reference duplicates without broad tenant locks.
  PERFORM pg_advisory_xact_lock(hashtextextended(org::text||'/'||env||'/'||command_key,0));
  IF merchant_ref IS NOT NULL THEN PERFORM pg_advisory_xact_lock(hashtextextended(org::text||'/'||env||'/ref/'||merchant_ref,1)); END IF;
  SELECT * INTO receipt FROM public.payment_command_receipts r WHERE r.organization_id=org AND r.environment=env AND r.command_key=$6;
  IF FOUND THEN
    SELECT * INTO STRICT op FROM public.payment_operations WHERE id=receipt.operation_id;
    IF receipt.request_fingerprint<>fingerprint OR op.business_deadline<>deadline OR op.http_timeout_ms<>timeout_ms
      THEN RAISE EXCEPTION 'Idempotency conflict' USING ERRCODE='23505'; END IF;
    RETURN op.payment_id;
  END IF;
  IF merchant_ref IS NOT NULL THEN
    SELECT * INTO op FROM public.payment_operations WHERE organization_id=org AND environment=env AND merchant_reference=merchant_ref;
    IF FOUND THEN
      IF op.request_fingerprint<>fingerprint OR op.business_deadline<>deadline OR op.http_timeout_ms<>timeout_ms
        THEN RAISE EXCEPTION 'Merchant reference conflict' USING ERRCODE='23505'; END IF;
      INSERT INTO public.payment_command_receipts VALUES(org,env,command_key,fingerprint,op.id,clock_timestamp());
      RETURN op.payment_id;
    END IF;
  END IF;
  IF deadline<=clock_timestamp() THEN RAISE EXCEPTION 'Business deadline elapsed' USING ERRCODE='22023'; END IF;
  SELECT * INTO b FROM public.merchant_provider_accounts WHERE id=binding AND organization_id=org AND environment=env FOR SHARE;
  IF NOT FOUND THEN RAISE EXCEPTION 'Binding denied' USING ERRCODE='42501'; END IF;
  SELECT * INTO route FROM public.provider_binding_eligibility(binding,'SALE',payment_method,ccy,value);
  IF NOT FOUND OR route.eligible IS NOT TRUE THEN RAISE EXCEPTION 'Binding ineligible' USING ERRCODE='23514'; END IF;
  SELECT * INTO g FROM public.service_grants WHERE id=worker_grant FOR SHARE;
  IF NOT FOUND OR g.scope_kind<>'PLATFORM' OR g.platform_entity_id<>b.platform_entity_id OR g.environment<>env
    OR g.revoked_at IS NOT NULL OR g.expires_at<=clock_timestamp()
    OR NOT g.permissions @> ARRAY['platform:payment:execute','platform:task:execute','platform:ledger:post','platform:provider_secret:execute']::text[]
    THEN RAISE EXCEPTION 'Worker grant unavailable' USING ERRCODE='42501'; END IF;
  IF EXISTS(SELECT 1 FROM public.idempotency_keys k WHERE k.organization_id=org AND k.environment=env AND k.operation='payment:create' AND k.idempotency_key=command_key)
    THEN RAISE EXCEPTION 'Command key already reserved' USING ERRCODE='23505'; END IF;
  pay:=gen_random_uuid(); operation:=gen_random_uuid(); task:=gen_random_uuid();
  INSERT INTO public.payments(id,organization_id,environment,merchant_provider_account_id,platform_entity_id,provider_account_id,amount,currency)
    VALUES(pay,org,env,b.id,b.platform_entity_id,b.provider_account_id,value,ccy);
  INSERT INTO public.payment_operations(id,organization_id,environment,payment_id,merchant_provider_account_id,platform_entity_id,
    provider_account_id,operation_kind,amount,currency,method,merchant_reference,request_fingerprint,routing_snapshot,business_deadline,http_timeout_ms)
    VALUES(operation,org,env,pay,b.id,b.platform_entity_id,b.provider_account_id,'SALE',value,ccy,payment_method,merchant_ref,fingerprint,
      jsonb_build_object('version',2,'bindingId',b.id,'bindingVersion',b.version,'accountId',b.provider_account_id,'adapter',route.adapter_key,
        'externalMerchantRef',b.external_merchant_ref,'externalAccountHolderRef',b.external_account_holder_ref,'externalBalanceRef',b.external_balance_ref,
        'selection','EXPLICIT_BINDING') || COALESCE(rule_snapshot,'{}'::jsonb),deadline,timeout_ms);
  INSERT INTO public.provider_attempts(id,organization_id,environment,operation_id,platform_entity_id,provider_account_id,provider_operation_id,adapter_key,sanitized_request)
    VALUES(gen_random_uuid(),org,env,operation,b.platform_entity_id,b.provider_account_id,gen_random_uuid(),route.adapter_key,
      jsonb_build_object('version',1,'amount',round(value,digits)::text,'currency',ccy,'method',payment_method));
  INSERT INTO public.payment_command_receipts VALUES(org,env,command_key,fingerprint,operation,clock_timestamp());
  INSERT INTO public.idempotency_keys(organization_id,environment,operation,idempotency_key,request_fingerprint,status,response,expires_at)
    VALUES(org,env,'payment:create',command_key,fingerprint,'SUCCEEDED',jsonb_build_object('paymentId',pay),clock_timestamp()+interval '24 hours');
  INSERT INTO public.worker_tasks(id,scope_kind,scope_id,platform_entity_id,environment,task_kind,task_type,aggregate_id,service_grant_id,service_id,payload,schema_version,correlation_id)
    VALUES(task,'PLATFORM',b.platform_entity_id,b.platform_entity_id,env,'SAGA','PAYMENT_EXECUTE',operation,g.id,g.service_id,'{}',1,current_setting('app.correlation_id',true));
  INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
    VALUES(gen_random_uuid(),'ORGANIZATION',org,org,env,'PAYMENT_CREATED',1,'PAYMENT',pay,0,current_setting('app.actor_kind',true),NULLIF(current_setting('app.actor_id',true),'')::uuid,current_setting('app.correlation_id',true),jsonb_build_object('paymentId',pay));
  INSERT INTO public.audit_log(id,scope_kind,scope_id,organization_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'ORGANIZATION',org,org,env,pay,'PAYMENT_CREATED','SUCCESS',current_setting('app.actor_kind',true),NULLIF(current_setting('app.actor_id',true),'')::uuid,current_setting('app.correlation_id',true));
  RETURN pay;
END $$;

REVOKE ALL ON FUNCTION payment_submit_with_route(uuid,numeric,text,text,text,text,text,timestamptz,integer,uuid,jsonb)
  FROM PUBLIC,app_user,app_worker;

-- The existing runtime entry point accepts only explicit bindings.
CREATE OR REPLACE FUNCTION payment_submit(binding uuid,value numeric,ccy text,payment_method text,merchant_ref text,
  command_key text,fingerprint text,deadline timestamptz,timeout_ms integer,worker_grant uuid) RETURNS uuid
LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT public.payment_submit_with_route($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,NULL::jsonb)
$$;

CREATE OR REPLACE FUNCTION merchant_payment_create(value numeric,ccy text,payment_method text,merchant_ref text,command_key text,binding uuid DEFAULT NULL) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE k public.merchant_api_keys; previous public.merchant_payment_commands; o public.payment_operations;
  b public.merchant_provider_accounts; policy public.merchant_execution_policies; g public.service_grants;
  selected uuid; rule_snapshot jsonb; pay uuid; request_hash text; fingerprint text; digits integer; deadline timestamptz; timeout_ms integer:=5000;
BEGIN
  k:=public.merchant_command_key('org:payment:create');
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
  IF FOUND THEN selected:=COALESCE(binding,o.merchant_provider_account_id);deadline:=o.business_deadline;timeout_ms:=o.http_timeout_ms;
  ELSE
    selected:=binding;deadline:=clock_timestamp()+interval '24 hours';
    IF selected IS NULL THEN
      SELECT r.merchant_provider_account_id,
        jsonb_build_object('selection','PRIORITY_RULE','ruleId',r.id,'ruleVersion',r.version,'priority',r.priority)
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
