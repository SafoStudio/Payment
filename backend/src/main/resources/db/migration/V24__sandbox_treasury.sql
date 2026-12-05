-- Explicitly provisioned SANDBOX treasury. No production policy, grant or scheduler is enabled.
CREATE TABLE payout_destinations (
 id uuid PRIMARY KEY, organization_id uuid NOT NULL REFERENCES organizations(id),
 environment varchar(8) NOT NULL CHECK(environment='SANDBOX'), binding_id uuid NOT NULL,
 version bigint NOT NULL CHECK(version>0), beneficiary_reference varchar(200) NOT NULL,
 currency varchar(3) NOT NULL REFERENCES ledger_currencies(currency), requested_by uuid NOT NULL REFERENCES users(id),
 state text NOT NULL DEFAULT 'REQUESTED' CHECK(state IN ('REQUESTED','VERIFIED','REVOKED')),
 verified_by uuid REFERENCES users(id), verified_auth_version bigint, verification_reference varchar(200),
 created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 FOREIGN KEY(organization_id,environment,binding_id) REFERENCES merchant_provider_accounts(organization_id,environment,id),
 UNIQUE(binding_id,version), UNIQUE(organization_id,environment,id),
 CHECK(state<>'VERIFIED' OR (verified_by IS NOT NULL AND verified_by<>requested_by AND verification_reference IS NOT NULL))
);
CREATE TABLE treasury_policies (
 provider_account_id uuid NOT NULL REFERENCES provider_accounts(id), currency varchar(3) NOT NULL REFERENCES ledger_currencies(currency),
 minimum_liquidity numeric(19,4) NOT NULL CHECK(minimum_liquidity>=0),
 maximum_payout numeric(19,4) NOT NULL CHECK(maximum_payout>0), enabled boolean NOT NULL DEFAULT false,
 PRIMARY KEY(provider_account_id,currency)
);
CREATE TABLE treasury_holds (
 id uuid PRIMARY KEY, organization_id uuid NOT NULL REFERENCES organizations(id), environment text NOT NULL CHECK(environment='SANDBOX'),
 platform_entity_id uuid NOT NULL REFERENCES platform_entities(id), currency varchar(3) NOT NULL REFERENCES ledger_currencies(currency),
 amount numeric(19,4) NOT NULL CHECK(amount>0), reason varchar(500) NOT NULL, created_by uuid NOT NULL REFERENCES users(id),
 released_at timestamptz, created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE TABLE payout_requests (
 id uuid PRIMARY KEY, organization_id uuid NOT NULL REFERENCES organizations(id), environment text NOT NULL CHECK(environment='SANDBOX'),
 platform_entity_id uuid NOT NULL REFERENCES platform_entities(id), binding_id uuid NOT NULL, provider_account_id uuid NOT NULL,
 destination_id uuid NOT NULL, destination_version bigint NOT NULL, beneficiary_reference varchar(200) NOT NULL,
 amount numeric(19,4) NOT NULL CHECK(amount>0), currency varchar(3) NOT NULL REFERENCES ledger_currencies(currency),
 request_reference varchar(100) NOT NULL, reason varchar(500) NOT NULL, requested_by uuid NOT NULL REFERENCES users(id),
 evidence_id uuid NOT NULL UNIQUE REFERENCES outbox_events(id), approval_id uuid UNIQUE REFERENCES ledger_approvals(id),
 state text NOT NULL DEFAULT 'REQUESTED' CHECK(state IN ('REQUESTED','RESERVED','IN_FLIGHT','PENDING','UNKNOWN','SUCCEEDED','FAILED','CANCELLED')),
 provider_reference varchar(255), outcome text CHECK(outcome IN ('SUCCEEDED','FAILED')),
 result_event_id uuid UNIQUE REFERENCES outbox_events(id), posted boolean NOT NULL DEFAULT false,
 dispatched_at timestamptz, lease_token uuid, lease_until timestamptz, fence bigint NOT NULL DEFAULT 0,
 next_attempt_at timestamptz NOT NULL DEFAULT clock_timestamp(), review_required boolean NOT NULL DEFAULT false,
 created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 FOREIGN KEY(organization_id,environment,binding_id,platform_entity_id,provider_account_id)
 REFERENCES merchant_provider_accounts(organization_id,environment,id,platform_entity_id,provider_account_id),
 FOREIGN KEY(organization_id,environment,destination_id) REFERENCES payout_destinations(organization_id,environment,id),
 UNIQUE(organization_id,environment,request_reference), UNIQUE(organization_id,environment,id),
 CHECK((lease_token IS NULL)=(lease_until IS NULL)), CHECK(NOT posted OR result_event_id IS NOT NULL),
 CHECK(outcome IS NULL OR result_event_id IS NOT NULL)
);
CREATE TABLE payout_observations (
 id uuid PRIMARY KEY, payout_id uuid NOT NULL REFERENCES payout_requests(id), fence bigint NOT NULL,
 action text NOT NULL CHECK(action IN ('SUBMIT','QUERY')), outcome text NOT NULL, provider_reference varchar(255),
 accepted boolean NOT NULL, created_at timestamptz NOT NULL DEFAULT clock_timestamp(), UNIQUE(payout_id,fence)
);
CREATE INDEX payout_recovery ON payout_requests(next_attempt_at,created_at,id) WHERE NOT posted;

CREATE FUNCTION treasury_audit(subject uuid, action_code text, org uuid DEFAULT NULL) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=NULLIF(current_setting('app.platform_entity_id',true),'')::uuid;
BEGIN
 INSERT INTO public.audit_log(id,scope_kind,scope_id,organization_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
 VALUES(gen_random_uuid(),CASE WHEN org IS NULL THEN 'PLATFORM' ELSE 'ORGANIZATION' END,COALESCE(org,entity),org,
 CASE WHEN org IS NULL THEN entity END,current_setting('app.environment',true),subject,action_code,'SUCCESS',
 current_setting('app.actor_kind',true),NULLIF(current_setting('app.actor_id',true),'')::uuid,current_setting('app.correlation_id',true));
END $$;
CREATE FUNCTION treasury_tenant(permission text) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid:=NULLIF(current_setting('app.organization_id',true),'')::uuid;
BEGIN
 IF current_setting('app.environment',true) IS DISTINCT FROM 'SANDBOX' OR current_setting('app.actor_kind',true) IS DISTINCT FROM 'USER'
 OR public.tenant_allowed(org,'SANDBOX',permission) IS NOT TRUE THEN RAISE EXCEPTION 'Sandbox tenant user required' USING ERRCODE='42501'; END IF;
 RETURN org;
END $$;
CREATE FUNCTION treasury_finance() RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=NULLIF(current_setting('app.platform_entity_id',true),'')::uuid;
BEGIN
 IF current_setting('app.environment',true) IS DISTINCT FROM 'SANDBOX' OR current_setting('app.actor_kind',true) IS DISTINCT FROM 'USER'
 OR public.platform_allowed(entity,'SANDBOX','platform:ledger:approve') IS NOT TRUE
 THEN RAISE EXCEPTION 'Sandbox finance required' USING ERRCODE='42501'; END IF;
 RETURN entity;
END $$;
CREATE FUNCTION treasury_service() RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
 IF current_setting('app.environment',true) IS DISTINCT FROM 'SANDBOX' THEN RAISE EXCEPTION 'Sandbox only' USING ERRCODE='42501'; END IF;
 PERFORM public.ledger_service_current('platform:treasury:execute');
 RETURN NULLIF(current_setting('app.platform_entity_id',true),'')::uuid;
END $$;
CREATE FUNCTION payout_destination_request(binding uuid, beneficiary text, money_currency text) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid:=public.treasury_tenant('org:payout_destination:request_change'); target uuid:=gen_random_uuid(); revision bigint;
BEGIN
 IF beneficiary IS NULL OR beneficiary !~ '^mock-bank:[A-Za-z0-9_-]{3,160}$' THEN RAISE EXCEPTION 'Mock bank reference required' USING ERRCODE='22023'; END IF;
 PERFORM 1 FROM public.merchant_provider_accounts WHERE id=binding AND organization_id=org AND environment='SANDBOX' FOR UPDATE;
 IF NOT FOUND THEN RAISE EXCEPTION 'Own binding required' USING ERRCODE='42501'; END IF;
 SELECT COALESCE(max(version),0)+1 INTO revision FROM public.payout_destinations WHERE binding_id=binding;
 INSERT INTO public.payout_destinations(id,organization_id,environment,binding_id,version,beneficiary_reference,currency,requested_by)
 VALUES(target,org,'SANDBOX',binding,revision,beneficiary,money_currency,public.execution_user());
 PERFORM public.treasury_audit(target,'PAYOUT_DESTINATION_REQUESTED',org); RETURN target;
END $$;
CREATE FUNCTION payout_destination_review(destination uuid, expected_version bigint, verification text, revoke boolean DEFAULT false) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_finance(); d public.payout_destinations; u public.users;
BEGIN
 SELECT d0.* INTO d FROM public.payout_destinations d0 JOIN public.merchant_provider_accounts b ON b.id=d0.binding_id
 WHERE d0.id=destination AND b.platform_entity_id=entity AND b.environment='SANDBOX' FOR UPDATE OF d0;
 IF NOT FOUND OR d.version IS DISTINCT FROM expected_version OR d.requested_by=public.execution_user()
 THEN RAISE EXCEPTION 'Independent destination review required' USING ERRCODE='42501'; END IF;
 IF verification IS NULL OR length(btrim(verification)) NOT BETWEEN 3 AND 200 THEN RAISE EXCEPTION 'Verification evidence required' USING ERRCODE='22023'; END IF;
 SELECT * INTO STRICT u FROM public.users WHERE id=public.execution_user() FOR SHARE;
 IF u.email_verified_at IS NULL THEN RAISE EXCEPTION 'Verified approver required' USING ERRCODE='42501'; END IF;
 IF NOT revoke AND d.state<>'REQUESTED' THEN RAISE EXCEPTION 'Destination already reviewed' USING ERRCODE='23514'; END IF;
 UPDATE public.payout_destinations SET state=CASE WHEN revoke THEN 'REVOKED' ELSE 'VERIFIED' END,
 verified_by=u.id,verified_auth_version=u.auth_version,verification_reference=verification WHERE id=d.id;
 PERFORM public.treasury_audit(d.id,CASE WHEN revoke THEN 'PAYOUT_DESTINATION_REVOKED' ELSE 'PAYOUT_DESTINATION_VERIFIED' END); RETURN d.id;
END $$;
CREATE FUNCTION payout_request(binding uuid, destination uuid, money_amount numeric, money_currency text, reference text, request_reason text) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid:=public.treasury_tenant('org:payout:request'); b public.merchant_provider_accounts; d public.payout_destinations;
 p public.payout_requests; target uuid:=gen_random_uuid(); evidence uuid:=gen_random_uuid(); m public.organization_memberships; digits integer;
BEGIN
 IF money_amount IS NULL OR money_amount<=0 OR money_amount>999999999999999.9999 OR reference IS NULL OR length(reference) NOT BETWEEN 1 AND 100
 OR request_reason IS NULL OR length(btrim(request_reason)) NOT BETWEEN 1 AND 500 THEN RAISE EXCEPTION 'Invalid payout request' USING ERRCODE='22023'; END IF;
 SELECT minor_units INTO digits FROM public.ledger_currencies WHERE currency=money_currency;
 IF digits IS NULL OR money_amount<>round(money_amount,digits) THEN RAISE EXCEPTION 'Invalid money precision' USING ERRCODE='22023'; END IF;
 SELECT * INTO b FROM public.merchant_provider_accounts WHERE id=binding AND organization_id=org AND environment='SANDBOX' FOR UPDATE;
 IF NOT FOUND THEN RAISE EXCEPTION 'Own binding required' USING ERRCODE='42501'; END IF;
 SELECT * INTO p FROM public.payout_requests WHERE organization_id=org AND environment='SANDBOX' AND request_reference=reference;
 IF FOUND THEN
 IF (p.binding_id,p.destination_id,p.amount,p.currency,p.reason) IS DISTINCT FROM (binding,destination,money_amount,money_currency,request_reason)
 THEN RAISE EXCEPTION 'Payout reference conflict' USING ERRCODE='23505'; END IF; RETURN p.id; END IF;
 SELECT * INTO d FROM public.payout_destinations WHERE id=destination AND organization_id=org AND binding_id=binding AND environment='SANDBOX' FOR SHARE;
 IF NOT FOUND OR d.state<>'VERIFIED' OR d.currency<>money_currency THEN RAISE EXCEPTION 'Verified destination required' USING ERRCODE='42501'; END IF;
 SELECT * INTO STRICT m FROM public.organization_memberships WHERE organization_id=org AND user_id=public.execution_user();
 INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
 VALUES(evidence,'ORGANIZATION',org,org,'SANDBOX','LEDGER_RESERVATION_REQUESTED',1,'MERCHANT_PROVIDER_ACCOUNT',binding,1,'USER',public.execution_user(),current_setting('app.correlation_id',true),
 jsonb_build_object('kind','PAYOUT','amount',money_amount::text,'currency',money_currency,'requestReference',reference,'reason',request_reason,
 'authenticationVersion',current_setting('app.authentication_version',true),'membershipVersion',m.version,'payoutId',target));
 INSERT INTO public.payout_requests(id,organization_id,environment,platform_entity_id,binding_id,provider_account_id,destination_id,destination_version,beneficiary_reference,amount,currency,request_reference,reason,requested_by,evidence_id)
 VALUES(target,org,'SANDBOX',b.platform_entity_id,b.id,b.provider_account_id,d.id,d.version,d.beneficiary_reference,money_amount,money_currency,reference,request_reason,public.execution_user(),evidence);
 PERFORM public.treasury_audit(target,'PAYOUT_REQUESTED',org); RETURN target;
END $$;

-- Extend the existing hash-bound approval with the exact verified beneficiary snapshot.
ALTER FUNCTION ledger_request_payload(uuid) RENAME TO ledger_request_payload_before_treasury;
CREATE FUNCTION ledger_request_payload(evidence uuid) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE payload jsonb; p public.payout_requests; d public.payout_destinations; u public.users;
BEGIN
 payload:=public.ledger_request_payload_before_treasury(evidence);
 IF payload->>'operation'='PAYOUT' THEN
 SELECT * INTO p FROM public.payout_requests WHERE evidence_id=evidence;
 IF NOT FOUND THEN RAISE EXCEPTION 'Payout request required' USING ERRCODE='23514'; END IF;
 SELECT * INTO STRICT d FROM public.payout_destinations WHERE id=p.destination_id FOR SHARE;
 SELECT * INTO u FROM public.users WHERE id=d.verified_by FOR SHARE;
 IF d.state<>'VERIFIED' OR u.status IS DISTINCT FROM 'ACTIVE' OR u.auth_version IS DISTINCT FROM d.verified_auth_version
 OR u.email_verified_at IS NULL OR NOT EXISTS(SELECT 1 FROM public.platform_user_roles WHERE user_id=u.id AND role='PLATFORM_FINANCE')
 THEN RAISE EXCEPTION 'Destination verification revoked' USING ERRCODE='42501'; END IF;
 payload:=payload||jsonb_build_object('payoutId',p.id,'destinationId',p.destination_id,'destinationVersion',p.destination_version,'beneficiaryReference',p.beneficiary_reference);
 END IF; RETURN payload;
END $$;
CREATE FUNCTION payout_prepare_approval(payout uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_service(); p public.payout_requests; target uuid;
BEGIN
 SELECT * INTO p FROM public.payout_requests WHERE id=payout AND platform_entity_id=entity AND environment='SANDBOX' FOR UPDATE;
 IF NOT FOUND OR p.state<>'REQUESTED' THEN RAISE EXCEPTION 'Requested payout required' USING ERRCODE='23514'; END IF;
 target:=public.ledger_prepare_approval(p.evidence_id);
 UPDATE public.payout_requests SET approval_id=target WHERE id=p.id; RETURN target;
END $$;
CREATE FUNCTION treasury_check_liquidity(payout uuid) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE p public.payout_requests; policy public.treasury_policies; book uuid; held numeric; risk numeric;
BEGIN
 SELECT * INTO STRICT p FROM public.payout_requests WHERE id=payout;
 SELECT id INTO STRICT book FROM public.books WHERE platform_entity_id=p.platform_entity_id AND environment='SANDBOX' AND currency=p.currency FOR UPDATE;
 SELECT * INTO policy FROM public.treasury_policies WHERE provider_account_id=p.provider_account_id AND currency=p.currency FOR SHARE;
 SELECT COALESCE(sum(amount),0) INTO held FROM public.ledger_reservations WHERE book_id=book AND provider_account_id=p.provider_account_id AND state IN ('OPEN','UNKNOWN') AND id IS DISTINCT FROM p.approval_id;
 SELECT COALESCE(sum(amount),0) INTO risk FROM public.treasury_holds WHERE organization_id=p.organization_id AND environment='SANDBOX' AND currency=p.currency AND released_at IS NULL;
 IF policy.enabled IS DISTINCT FROM true OR p.amount>policy.maximum_payout
 OR public.ledger_balance(book,'PSP_AVAILABLE',NULL,p.provider_account_id)-held-p.amount<policy.minimum_liquidity
 OR public.ledger_balance(book,'MERCHANT_RECEIVABLE',p.organization_id,NULL)>0
 OR public.ledger_balance(book,'MERCHANT_AVAILABLE',p.organization_id,NULL)
   +(CASE WHEN p.state='REQUESTED' THEN 0 ELSE p.amount END)-risk<p.amount
 THEN RAISE EXCEPTION 'Treasury policy, hold, receivable or liquidity limit' USING ERRCODE='23514'; END IF;
END $$;
CREATE FUNCTION payout_reserve(payout uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_service(); p public.payout_requests;
BEGIN
 SELECT * INTO p FROM public.payout_requests WHERE id=payout AND platform_entity_id=entity AND environment='SANDBOX' FOR UPDATE;
 IF NOT FOUND OR p.approval_id IS NULL THEN RAISE EXCEPTION 'Approved payout required' USING ERRCODE='23514'; END IF;
 IF p.state<>'REQUESTED' THEN RETURN p.id; END IF;
 PERFORM public.treasury_check_liquidity(p.id); PERFORM public.ledger_reserve(p.approval_id);
 UPDATE public.payout_requests SET state='RESERVED' WHERE id=p.id;
 PERFORM public.treasury_audit(p.id,'PAYOUT_RESERVED'); RETURN p.id;
END $$;
ALTER FUNCTION ledger_reserve(uuid) RENAME TO ledger_reserve_before_treasury;
CREATE FUNCTION ledger_reserve(approval uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE p public.payout_requests;
BEGIN
 SELECT * INTO p FROM public.payout_requests WHERE approval_id=approval;
 IF FOUND THEN
 PERFORM public.treasury_service();
 IF p.state='CANCELLED' THEN RAISE EXCEPTION 'Cancelled payout' USING ERRCODE='23514'; END IF;
 PERFORM public.treasury_check_liquidity(p.id);
 END IF;
 RETURN public.ledger_reserve_before_treasury(approval);
END $$;
REVOKE ALL ON FUNCTION ledger_reserve_before_treasury(uuid),ledger_reserve(uuid) FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION ledger_reserve(uuid) TO app_user;
CREATE FUNCTION payout_dispatch(payout uuid) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_service(); p public.payout_requests; action text; token uuid:=gen_random_uuid(); adapter text;
BEGIN
 SELECT * INTO p FROM public.payout_requests WHERE id=payout AND platform_entity_id=entity AND environment='SANDBOX' FOR UPDATE;
 IF FOUND AND p.state='CANCELLED' AND p.approval_id IS NOT NULL AND NOT p.posted THEN RETURN jsonb_build_object('action','RELEASE','payoutId',p.id); END IF;
 IF NOT FOUND OR p.state IN ('REQUESTED','CANCELLED') OR p.posted OR p.review_required OR p.next_attempt_at>clock_timestamp()
 OR p.lease_until>clock_timestamp() THEN RETURN NULL; END IF;
 IF p.outcome IS NOT NULL THEN RETURN jsonb_build_object('action','ACCOUNTING','payoutId',p.id); END IF;
 IF p.dispatched_at IS NULL THEN
 PERFORM public.ledger_checked_approval(p.approval_id,'platform:ledger:post'); PERFORM public.treasury_check_liquidity(p.id);
 action:='SUBMIT'; ELSE action:='QUERY'; END IF;
 SELECT c.adapter_key INTO adapter FROM public.provider_accounts a JOIN public.providers c ON c.id=a.provider_id
 JOIN public.merchant_provider_accounts b ON b.id=p.binding_id
 WHERE a.id=p.provider_account_id AND a.status='ACTIVE' AND a.status_enabled AND b.status_enabled AND b.verification_status='VERIFIED';
 IF adapter IS NULL OR adapter NOT IN ('atlas-card-mock','river-bank-mock','orbit-wallet-mock','summit-pay-mock')
 THEN RAISE EXCEPTION 'Active sandbox treasury source required' USING ERRCODE='42501'; END IF;
 UPDATE public.payout_requests SET state=CASE WHEN dispatched_at IS NULL THEN 'IN_FLIGHT' ELSE state END,
 dispatched_at=COALESCE(dispatched_at,clock_timestamp()),lease_token=token,lease_until=clock_timestamp()+interval '30 seconds',fence=fence+1 WHERE id=p.id;
 PERFORM public.treasury_audit(p.id,'PAYOUT_'||action);
 RETURN jsonb_build_object('action',action,'payoutId',p.id,'token',token,'fence',p.fence+1,'accountId',p.provider_account_id,
 'adapter',adapter,'amount',p.amount::text,'currency',p.currency,'beneficiaryReference',p.beneficiary_reference,'providerReference',p.provider_reference);
END $$;
CREATE FUNCTION payout_event(payout uuid, event_code text) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE p public.payout_requests; target uuid:=gen_random_uuid();
BEGIN
 SELECT * INTO STRICT p FROM public.payout_requests WHERE id=payout;
 INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
 VALUES(target,'ORGANIZATION',p.organization_id,p.organization_id,'SANDBOX',event_code,1,'LEDGER_RESERVATION',p.approval_id,p.fence+1,'SERVICE',
 NULLIF(current_setting('app.actor_id',true),'')::uuid,current_setting('app.correlation_id',true),jsonb_build_object('payoutId',p.id,'providerReference',p.provider_reference)); RETURN target;
END $$;
CREATE FUNCTION payout_record(payout uuid, token uuid, expected_fence bigint, result text, remote_reference text) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_service(); p public.payout_requests; accepted boolean; final_state text; evidence uuid;
BEGIN
 SELECT * INTO p FROM public.payout_requests WHERE id=payout AND platform_entity_id=entity AND environment='SANDBOX' FOR UPDATE;
 IF NOT FOUND OR p.lease_token IS DISTINCT FROM token OR p.fence IS DISTINCT FROM expected_fence OR p.lease_until<=clock_timestamp() OR p.outcome IS NOT NULL THEN RETURN false; END IF;
 IF result IS NULL OR result NOT IN ('CONFIRMED_SUCCESS','FINAL_DECLINE','PENDING','UNKNOWN','TRANSIENT_FAILURE','CONFIGURATION_ERROR','VALIDATION_REJECTED')
 OR (remote_reference IS NOT NULL AND length(remote_reference) NOT BETWEEN 1 AND 255) OR (result='CONFIRMED_SUCCESS' AND remote_reference IS NULL)
 THEN RAISE EXCEPTION 'Invalid provider observation' USING ERRCODE='22023'; END IF;
 accepted:=p.provider_reference IS NULL OR remote_reference IS NULL OR p.provider_reference=remote_reference;
 INSERT INTO public.payout_observations(id,payout_id,fence,action,outcome,provider_reference,accepted)
 VALUES(gen_random_uuid(),p.id,p.fence,CASE WHEN p.state='IN_FLIGHT' THEN 'SUBMIT' ELSE 'QUERY' END,result,remote_reference,accepted);
 final_state:=CASE result WHEN 'CONFIRMED_SUCCESS' THEN 'SUCCEEDED' WHEN 'FINAL_DECLINE' THEN 'FAILED' ELSE NULL END;
 UPDATE public.payout_requests SET state=CASE WHEN NOT accepted THEN 'UNKNOWN' WHEN final_state IS NOT NULL THEN final_state WHEN result='PENDING' THEN 'PENDING' ELSE 'UNKNOWN' END,
 provider_reference=COALESCE(p.provider_reference,remote_reference),review_required=NOT accepted OR result IN ('CONFIGURATION_ERROR','VALIDATION_REJECTED'),
 lease_token=NULL,lease_until=NULL,next_attempt_at=clock_timestamp()+interval '2 seconds' WHERE id=p.id;
 IF accepted AND final_state IS NOT NULL THEN
 evidence:=public.payout_event(p.id,CASE final_state WHEN 'SUCCEEDED' THEN 'RESERVATION_SUCCEEDED' ELSE 'RESERVATION_FAILED' END);
 UPDATE public.payout_requests SET outcome=final_state,result_event_id=evidence WHERE id=p.id;
 ELSE evidence:=public.payout_event(p.id,'RESERVATION_UNKNOWN'); PERFORM public.ledger_settle_reservation(evidence); END IF;
 PERFORM public.treasury_audit(p.id,'PAYOUT_OBSERVED'); RETURN true;
END $$;
CREATE FUNCTION payout_post(payout uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_service(); p public.payout_requests;
BEGIN
 SELECT * INTO p FROM public.payout_requests WHERE id=payout AND platform_entity_id=entity AND environment='SANDBOX' FOR UPDATE;
 IF NOT FOUND OR p.outcome IS NULL THEN RAISE EXCEPTION 'Authoritative payout outcome required' USING ERRCODE='23514'; END IF;
 IF p.posted THEN RETURN p.id; END IF;
 PERFORM public.ledger_settle_reservation(p.result_event_id);
 UPDATE public.payout_requests SET posted=true WHERE id=p.id;
 PERFORM public.treasury_audit(p.id,'PAYOUT_POSTED'); RETURN p.id;
END $$;
CREATE FUNCTION payout_cancel(payout uuid) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid:=public.treasury_tenant('org:payout:cancel'); p public.payout_requests;
BEGIN
 SELECT * INTO p FROM public.payout_requests WHERE id=payout AND organization_id=org AND environment='SANDBOX' FOR UPDATE;
 IF NOT FOUND THEN RETURN false; END IF;
 IF p.state='CANCELLED' THEN RETURN true; END IF;
 IF p.state NOT IN ('REQUESTED','RESERVED') OR p.dispatched_at IS NOT NULL THEN RAISE EXCEPTION 'Only undispatched payout can be cancelled' USING ERRCODE='23514'; END IF;
 UPDATE public.payout_requests SET state='CANCELLED' WHERE id=p.id;
 PERFORM public.treasury_audit(p.id,'PAYOUT_CANCELLED',org); RETURN true;
END $$;
CREATE FUNCTION payout_release_cancelled(payout uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_service(); p public.payout_requests; evidence uuid;
BEGIN
 SELECT * INTO p FROM public.payout_requests WHERE id=payout AND platform_entity_id=entity AND environment='SANDBOX' FOR UPDATE;
 IF NOT FOUND OR p.state<>'CANCELLED' OR p.dispatched_at IS NOT NULL THEN RAISE EXCEPTION 'Undispatched cancelled payout required' USING ERRCODE='23514'; END IF;
 IF p.posted OR NOT EXISTS(SELECT 1 FROM public.ledger_reservations WHERE id=p.approval_id) THEN RETURN p.id; END IF;
 evidence:=public.payout_event(p.id,'RESERVATION_FAILED'); PERFORM public.ledger_settle_reservation(evidence);
 UPDATE public.payout_requests SET result_event_id=evidence,posted=true WHERE id=p.id;
 PERFORM public.treasury_audit(p.id,'PAYOUT_CANCEL_RESERVE_RELEASED'); RETURN p.id;
END $$;

CREATE FUNCTION treasury_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP='DELETE' THEN RAISE EXCEPTION 'Immutable treasury record' USING ERRCODE='23514'; END IF;
 IF TG_TABLE_NAME='payout_requests' THEN
 IF (to_jsonb(NEW)-ARRAY['approval_id','state','provider_reference','outcome','result_event_id','posted','dispatched_at','lease_token','lease_until','fence','next_attempt_at','review_required'])
 IS DISTINCT FROM (to_jsonb(OLD)-ARRAY['approval_id','state','provider_reference','outcome','result_event_id','posted','dispatched_at','lease_token','lease_until','fence','next_attempt_at','review_required'])
 OR OLD.posted OR (OLD.outcome IS NOT NULL AND NEW.outcome IS DISTINCT FROM OLD.outcome)
 THEN RAISE EXCEPTION 'Immutable payout intent/outcome' USING ERRCODE='23514'; END IF;
 ELSE
 IF (to_jsonb(NEW)-ARRAY['state','verified_by','verified_auth_version','verification_reference']) IS DISTINCT FROM
 (to_jsonb(OLD)-ARRAY['state','verified_by','verified_auth_version','verification_reference']) OR OLD.state='REVOKED'
 THEN RAISE EXCEPTION 'Immutable destination version' USING ERRCODE='23514'; END IF;
 END IF; RETURN NEW;
END $$;
CREATE TRIGGER payout_immutable BEFORE UPDATE OR DELETE ON payout_requests FOR EACH ROW EXECUTE FUNCTION treasury_immutable();
CREATE TRIGGER payout_destination_immutable BEFORE UPDATE OR DELETE ON payout_destinations FOR EACH ROW EXECUTE FUNCTION treasury_immutable();
CREATE TRIGGER payout_observation_immutable BEFORE UPDATE OR DELETE ON payout_observations FOR EACH ROW EXECUTE FUNCTION ledger_immutable();
ALTER TABLE payout_destinations ENABLE ROW LEVEL SECURITY;
ALTER TABLE payout_destinations FORCE ROW LEVEL SECURITY;
CREATE POLICY destination_read ON payout_destinations FOR SELECT USING (
 tenant_allowed(organization_id,environment,'org:payout_destination:read') OR EXISTS(SELECT 1 FROM merchant_provider_accounts b WHERE b.id=binding_id AND platform_allowed(b.platform_entity_id,environment,'platform:treasury:read')));
ALTER TABLE payout_requests ENABLE ROW LEVEL SECURITY;
ALTER TABLE payout_requests FORCE ROW LEVEL SECURITY;
CREATE POLICY payout_read ON payout_requests FOR SELECT USING (
 tenant_allowed(organization_id,environment,'org:payout:read') OR platform_allowed(platform_entity_id,environment,'platform:treasury:read'));
ALTER TABLE treasury_holds ENABLE ROW LEVEL SECURITY;
ALTER TABLE treasury_holds FORCE ROW LEVEL SECURITY;
CREATE POLICY hold_read ON treasury_holds FOR SELECT USING (tenant_allowed(organization_id,environment,'org:payout:read') OR platform_allowed(platform_entity_id,environment,'platform:treasury:read'));
REVOKE ALL ON payout_destinations,payout_requests,payout_observations,treasury_policies,treasury_holds FROM PUBLIC,app_user,app_worker;
GRANT SELECT ON payout_destinations,payout_requests,treasury_holds TO app_user;
REVOKE ALL ON FUNCTION treasury_audit(uuid,text,uuid),treasury_tenant(text),treasury_finance(),treasury_service(),
 payout_destination_request(uuid,text,text),payout_destination_review(uuid,bigint,text,boolean),payout_request(uuid,uuid,numeric,text,text,text),
 ledger_request_payload_before_treasury(uuid),ledger_request_payload(uuid),payout_prepare_approval(uuid),treasury_check_liquidity(uuid),payout_reserve(uuid),
 payout_dispatch(uuid),payout_event(uuid,text),payout_record(uuid,uuid,bigint,text,text),payout_post(uuid),payout_cancel(uuid),treasury_immutable() FROM PUBLIC,app_user,app_worker;
REVOKE ALL ON FUNCTION payout_release_cancelled(uuid) FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION payout_release_cancelled(uuid) TO app_user;
GRANT EXECUTE ON FUNCTION payout_destination_request(uuid,text,text),payout_destination_review(uuid,bigint,text,boolean),payout_request(uuid,uuid,numeric,text,text,text),
 payout_prepare_approval(uuid),payout_reserve(uuid),payout_dispatch(uuid),payout_record(uuid,uuid,bigint,text,text),payout_post(uuid),payout_cancel(uuid) TO app_user;

ALTER FUNCTION provider_execute_authorize(uuid,text) RENAME TO provider_execute_authorize_before_treasury;
CREATE FUNCTION provider_execute_authorize(account uuid,operation text) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid;
BEGIN
 IF operation NOT IN ('PAYOUT','REPORT') THEN PERFORM public.provider_execute_authorize_before_treasury(account,operation); RETURN; END IF;
 entity:=public.treasury_service();
 IF NOT EXISTS(SELECT 1 FROM public.provider_accounts a JOIN public.providers p ON p.id=a.provider_id
 WHERE a.id=account AND a.platform_entity_id=entity AND a.environment='SANDBOX' AND a.status='ACTIVE' AND a.status_enabled
 AND p.adapter_key IN ('atlas-card-mock','river-bank-mock','orbit-wallet-mock','summit-pay-mock'))
 OR public.platform_allowed(entity,'SANDBOX','platform:provider_secret:execute') IS NOT TRUE
 THEN RAISE EXCEPTION 'Sandbox treasury source denied' USING ERRCODE='42501'; END IF;
END $$;
REVOKE ALL ON FUNCTION provider_execute_authorize_before_treasury(uuid,text),provider_execute_authorize(uuid,text) FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION provider_execute_authorize(uuid,text) TO app_user;
