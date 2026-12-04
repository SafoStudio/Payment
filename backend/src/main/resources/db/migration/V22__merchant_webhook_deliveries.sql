-- Independent per-recipient delivery state. Never ACK the domain outbox on an HTTP response.
CREATE TABLE merchant_webhook_endpoints (
  id uuid PRIMARY KEY,organization_id uuid NOT NULL REFERENCES organizations(id),environment varchar(8) NOT NULL CHECK(environment='SANDBOX'),
  url text NOT NULL CHECK(length(url) BETWEEN 10 AND 2048),subscriptions text[] NOT NULL CHECK(cardinality(subscriptions) BETWEEN 1 AND 8
    AND array_position(subscriptions,NULL) IS NULL AND subscriptions <@ ARRAY['payment.created','payment.updated','payment.captured','payment.funded','refund.requested','refund.approved','refund.updated','refund.cancelled']::text[]),
  enabled boolean NOT NULL DEFAULT true,signing_version integer NOT NULL DEFAULT 1 CHECK(signing_version>0),version bigint NOT NULL DEFAULT 0,
  created_by uuid NOT NULL REFERENCES users(id),created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  UNIQUE(organization_id,environment,id)
);
CREATE TABLE merchant_webhook_keys (
  endpoint_id uuid NOT NULL REFERENCES merchant_webhook_endpoints(id),signing_version integer NOT NULL CHECK(signing_version>0),
  ciphertext text NOT NULL CHECK(length(ciphertext) BETWEEN 40 AND 16384),master_version integer NOT NULL CHECK(master_version>0),
  created_at timestamptz NOT NULL DEFAULT clock_timestamp(),PRIMARY KEY(endpoint_id,signing_version)
);
ALTER TABLE merchant_webhook_endpoints ADD CONSTRAINT merchant_webhook_current_key
  FOREIGN KEY(id,signing_version) REFERENCES merchant_webhook_keys(endpoint_id,signing_version) DEFERRABLE INITIALLY DEFERRED;
CREATE TABLE merchant_webhook_events (
  id uuid PRIMARY KEY,organization_id uuid NOT NULL,environment varchar(8) NOT NULL,
  scope_kind varchar(16) NOT NULL DEFAULT 'ORGANIZATION' CHECK(scope_kind='ORGANIZATION'),
  event_type varchar(40) NOT NULL,body text NOT NULL CHECK(octet_length(body)<=65536),created_at timestamptz NOT NULL,
  UNIQUE(organization_id,environment,id),
  FOREIGN KEY(scope_kind,organization_id,environment,id) REFERENCES outbox_events(scope_kind,scope_id,environment,id),
  CHECK(jsonb_typeof(body::jsonb)='object' AND body::jsonb @> jsonb_build_object('id',id,'organizationId',organization_id,'environment',environment,'type',event_type,'schemaVersion',1))
);
CREATE TABLE merchant_webhook_deliveries (
  id uuid PRIMARY KEY,organization_id uuid NOT NULL,environment varchar(8) NOT NULL,endpoint_id uuid NOT NULL,event_id uuid NOT NULL,
  state varchar(16) NOT NULL DEFAULT 'PENDING' CHECK(state IN ('PENDING','LEASED','SUCCEEDED','DEAD')),
  attempt_count integer NOT NULL DEFAULT 0 CHECK(attempt_count BETWEEN 0 AND 8),replay_count integer NOT NULL DEFAULT 0 CHECK(replay_count BETWEEN 0 AND 5),
  next_attempt_at timestamptz NOT NULL DEFAULT clock_timestamp(),lease_token uuid,lease_until timestamptz,fence bigint NOT NULL DEFAULT 0,
  signing_version integer,service_grant_id uuid REFERENCES service_grants(id),grant_version bigint,service_id uuid,
  last_status integer,last_error_code varchar(80),delivered_at timestamptz,created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  FOREIGN KEY(organization_id,environment,endpoint_id) REFERENCES merchant_webhook_endpoints(organization_id,environment,id),
  FOREIGN KEY(organization_id,environment,event_id) REFERENCES merchant_webhook_events(organization_id,environment,id),
  FOREIGN KEY(endpoint_id,signing_version) REFERENCES merchant_webhook_keys(endpoint_id,signing_version),
  UNIQUE(endpoint_id,event_id),CHECK((state='LEASED')=(lease_token IS NOT NULL AND lease_until IS NOT NULL)),
  CHECK(state<>'LEASED' OR (signing_version IS NOT NULL AND service_grant_id IS NOT NULL AND grant_version IS NOT NULL AND service_id IS NOT NULL))
);
CREATE INDEX ix_merchant_delivery_due ON merchant_webhook_deliveries(endpoint_id,next_attempt_at,created_at,id) WHERE state IN ('PENDING','LEASED');
CREATE INDEX ix_merchant_delivery_history ON merchant_webhook_deliveries(organization_id,environment,created_at DESC,id DESC);
CREATE TABLE merchant_webhook_attempts (
  id uuid PRIMARY KEY,delivery_id uuid NOT NULL REFERENCES merchant_webhook_deliveries(id),fence bigint NOT NULL,
  signing_version integer NOT NULL,started_at timestamptz NOT NULL,completed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  http_status integer,error_code varchar(80),outcome varchar(16) NOT NULL CHECK(outcome IN ('SUCCEEDED','RETRY','DEAD')),
  service_grant_id uuid NOT NULL REFERENCES service_grants(id),grant_version bigint NOT NULL,service_id uuid NOT NULL,
  UNIQUE(delivery_id,fence)
);
CREATE TABLE merchant_webhook_workers (
  organization_id uuid NOT NULL REFERENCES organizations(id),environment varchar(8) NOT NULL CHECK(environment='SANDBOX'),
  service_grant_id uuid NOT NULL REFERENCES service_grants(id),PRIMARY KEY(organization_id,environment)
);
ALTER TABLE merchant_webhook_endpoints ENABLE ROW LEVEL SECURITY;
ALTER TABLE merchant_webhook_endpoints FORCE ROW LEVEL SECURITY;
ALTER TABLE merchant_webhook_keys ENABLE ROW LEVEL SECURITY;
ALTER TABLE merchant_webhook_keys FORCE ROW LEVEL SECURITY;
ALTER TABLE merchant_webhook_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE merchant_webhook_events FORCE ROW LEVEL SECURITY;
ALTER TABLE merchant_webhook_deliveries ENABLE ROW LEVEL SECURITY;
ALTER TABLE merchant_webhook_deliveries FORCE ROW LEVEL SECURITY;
ALTER TABLE merchant_webhook_attempts ENABLE ROW LEVEL SECURITY;
ALTER TABLE merchant_webhook_attempts FORCE ROW LEVEL SECURITY;
ALTER TABLE merchant_webhook_workers ENABLE ROW LEVEL SECURITY;
ALTER TABLE merchant_webhook_workers FORCE ROW LEVEL SECURITY;
CREATE POLICY merchant_webhook_endpoint_read ON merchant_webhook_endpoints FOR SELECT USING(tenant_allowed(organization_id,environment,'org:webhook:read'));
CREATE POLICY merchant_webhook_delivery_read ON merchant_webhook_deliveries FOR SELECT USING(tenant_allowed(organization_id,environment,'org:webhook:read'));
CREATE POLICY merchant_webhook_attempt_read ON merchant_webhook_attempts FOR SELECT USING(EXISTS(
  SELECT 1 FROM merchant_webhook_deliveries d WHERE d.id=delivery_id AND tenant_allowed(d.organization_id,d.environment,'org:webhook:read')));
GRANT SELECT ON merchant_webhook_endpoints TO app_user;
CREATE VIEW merchant_webhook_history WITH (security_barrier=true) AS
  SELECT d.id,d.organization_id,d.environment,d.endpoint_id,d.event_id,event.event_type,d.state,d.attempt_count,d.replay_count,
    d.next_attempt_at,d.last_status,d.last_error_code,d.delivered_at,d.created_at
    FROM merchant_webhook_deliveries d JOIN merchant_webhook_events event ON event.id=d.event_id
    WHERE tenant_allowed(d.organization_id,d.environment,'org:webhook:read');
CREATE VIEW merchant_webhook_attempt_history WITH (security_barrier=true) AS
  SELECT a.id,a.delivery_id,a.fence,a.signing_version,a.started_at,a.completed_at,a.http_status,a.error_code,a.outcome
    FROM merchant_webhook_attempts a JOIN merchant_webhook_deliveries d ON d.id=a.delivery_id
    WHERE tenant_allowed(d.organization_id,d.environment,'org:webhook:read');
GRANT SELECT ON merchant_webhook_history,merchant_webhook_attempt_history TO app_user;

CREATE FUNCTION merchant_webhook_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP='DELETE' OR TG_TABLE_NAME IN ('merchant_webhook_events','merchant_webhook_attempts','merchant_webhook_keys') THEN
    RAISE EXCEPTION 'Immutable merchant webhook evidence' USING ERRCODE='23514'; END IF;
  IF TG_TABLE_NAME='merchant_webhook_endpoints' AND (to_jsonb(NEW)-ARRAY['enabled','signing_version','version'])
    IS DISTINCT FROM (to_jsonb(OLD)-ARRAY['enabled','signing_version','version']) THEN
    RAISE EXCEPTION 'Immutable webhook destination' USING ERRCODE='23514'; END IF;
  IF TG_TABLE_NAME='merchant_webhook_endpoints' THEN
    IF NEW.version<=OLD.version OR NEW.signing_version<OLD.signing_version THEN
      RAISE EXCEPTION 'Webhook configuration version must advance' USING ERRCODE='23514'; END IF;
  END IF;
  IF TG_TABLE_NAME='merchant_webhook_deliveries' THEN
    IF (NEW.id,NEW.organization_id,NEW.environment,NEW.endpoint_id,NEW.event_id,NEW.created_at)
      IS DISTINCT FROM (OLD.id,OLD.organization_id,OLD.environment,OLD.endpoint_id,OLD.event_id,OLD.created_at) THEN
      RAISE EXCEPTION 'Immutable webhook delivery identity' USING ERRCODE='23514'; END IF;
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER merchant_webhook_endpoint_immutable BEFORE UPDATE OR DELETE ON merchant_webhook_endpoints FOR EACH ROW EXECUTE FUNCTION merchant_webhook_immutable();
CREATE TRIGGER merchant_webhook_key_immutable BEFORE UPDATE OR DELETE ON merchant_webhook_keys FOR EACH ROW EXECUTE FUNCTION merchant_webhook_immutable();
CREATE TRIGGER merchant_webhook_event_immutable BEFORE UPDATE OR DELETE ON merchant_webhook_events FOR EACH ROW EXECUTE FUNCTION merchant_webhook_immutable();
CREATE TRIGGER merchant_webhook_attempt_immutable BEFORE UPDATE OR DELETE ON merchant_webhook_attempts FOR EACH ROW EXECUTE FUNCTION merchant_webhook_immutable();
CREATE TRIGGER merchant_webhook_delivery_immutable BEFORE UPDATE OR DELETE ON merchant_webhook_deliveries FOR EACH ROW EXECUTE FUNCTION merchant_webhook_immutable();

CREATE FUNCTION merchant_webhook_manager() RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid:=NULLIF(current_setting('app.organization_id',true),'')::uuid;
BEGIN
  PERFORM 1 FROM public.organizations WHERE id=org AND status='ACTIVE' FOR SHARE;
  IF NOT FOUND OR current_setting('app.actor_kind',true) IS DISTINCT FROM 'USER'
    OR current_setting('app.environment',true) IS DISTINCT FROM 'SANDBOX'
    OR public.tenant_allowed(org,'SANDBOX','org:webhook:write') IS NOT TRUE THEN
    RAISE EXCEPTION 'Webhook management denied' USING ERRCODE='42501'; END IF;
  PERFORM 1 FROM public.organization_memberships m JOIN public.users u ON u.id=m.user_id
    WHERE m.organization_id=org AND m.user_id=public.execution_user() AND m.status='ACTIVE' AND m.role IN ('OWNER','ADMIN','DEVELOPER')
      AND m.version=NULLIF(current_setting('app.authorization_version',true),'')::bigint
      AND u.status='ACTIVE' AND u.email_verified_at IS NOT NULL AND u.auth_version=NULLIF(current_setting('app.authentication_version',true),'')::bigint FOR SHARE OF m,u;
  IF NOT FOUND THEN RAISE EXCEPTION 'Current webhook manager required' USING ERRCODE='42501'; END IF;
  PERFORM pg_advisory_xact_lock(hashtextextended(org::text||'/merchant-webhooks',22));
  RETURN org;
END $$;
CREATE FUNCTION merchant_webhook_create(target uuid,destination text,events text[],cipher text,master integer) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid;
BEGIN
  org:=public.merchant_webhook_manager();
  IF target IS NULL OR destination IS NULL OR length(destination)>2048 OR destination !~ '^https?://'
    OR cipher IS NULL OR master IS NULL OR events IS NULL OR cardinality(events)<1
    THEN RAISE EXCEPTION 'Invalid webhook endpoint' USING ERRCODE='22023'; END IF;
  IF (SELECT count(*) FROM public.merchant_webhook_endpoints WHERE organization_id=org AND environment='SANDBOX')>=100
    THEN RAISE EXCEPTION 'Webhook endpoint limit reached' USING ERRCODE='22023'; END IF;
  INSERT INTO public.merchant_webhook_endpoints(id,organization_id,environment,url,subscriptions,created_by) VALUES(target,org,'SANDBOX',destination,events,public.execution_user());
  INSERT INTO public.merchant_webhook_keys(endpoint_id,signing_version,ciphertext,master_version) VALUES(target,1,cipher,master);
  INSERT INTO public.audit_log(id,scope_kind,scope_id,organization_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'ORGANIZATION',org,org,'SANDBOX',target,'MERCHANT_WEBHOOK_CREATED','SUCCESS','USER',public.execution_user(),current_setting('app.correlation_id',true));
  RETURN target;
END $$;
CREATE FUNCTION merchant_webhook_configure(target uuid,expected_version bigint,enable boolean,cipher text DEFAULT NULL,master integer DEFAULT NULL) RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid;e public.merchant_webhook_endpoints;next_key integer;
BEGIN
  org:=public.merchant_webhook_manager();
  SELECT * INTO e FROM public.merchant_webhook_endpoints WHERE id=target AND organization_id=org AND environment='SANDBOX' FOR UPDATE;
  IF NOT FOUND OR e.version IS DISTINCT FROM expected_version OR enable IS NULL OR ((cipher IS NULL)<>(master IS NULL)) THEN
    RAISE EXCEPTION 'Endpoint unavailable or version changed' USING ERRCODE='23505'; END IF;
  next_key:=e.signing_version;
  IF cipher IS NOT NULL THEN
    next_key:=next_key+1;
    INSERT INTO public.merchant_webhook_keys(endpoint_id,signing_version,ciphertext,master_version) VALUES(e.id,next_key,cipher,master);
  END IF;
  UPDATE public.merchant_webhook_endpoints SET enabled=enable,signing_version=next_key,version=version+1 WHERE id=e.id;
  INSERT INTO public.audit_log(id,scope_kind,scope_id,organization_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'ORGANIZATION',org,org,'SANDBOX',target,CASE WHEN cipher IS NULL THEN 'MERCHANT_WEBHOOK_CONFIGURED' ELSE 'MERCHANT_WEBHOOK_ROTATED' END,'SUCCESS','USER',public.execution_user(),current_setting('app.correlation_id',true));
  RETURN next_key;
END $$;
CREATE FUNCTION merchant_webhook_replay(target uuid) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid;d public.merchant_webhook_deliveries;
BEGIN
  org:=public.merchant_webhook_manager();
  SELECT * INTO d FROM public.merchant_webhook_deliveries WHERE id=target AND organization_id=org AND environment='SANDBOX';
  IF NOT FOUND THEN RETURN false; END IF;
  PERFORM 1 FROM public.merchant_webhook_endpoints WHERE id=d.endpoint_id AND enabled FOR UPDATE;
  IF NOT FOUND THEN RETURN false; END IF;
  SELECT * INTO STRICT d FROM public.merchant_webhook_deliveries WHERE id=target FOR UPDATE;
  IF d.state NOT IN ('SUCCEEDED','DEAD') OR d.replay_count>=5 THEN RETURN false; END IF;
  UPDATE public.merchant_webhook_deliveries SET state='PENDING',replay_count=replay_count+1,attempt_count=0,next_attempt_at=clock_timestamp(),
    last_error_code=NULL,last_status=NULL,lease_token=NULL,lease_until=NULL WHERE id=d.id;
  INSERT INTO public.audit_log(id,scope_kind,scope_id,organization_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'ORGANIZATION',org,org,'SANDBOX',target,'MERCHANT_WEBHOOK_REPLAYED','QUEUED','USER',public.execution_user(),current_setting('app.correlation_id',true));
  RETURN true;
END $$;

CREATE FUNCTION merchant_webhook_fanout() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE kind text;data jsonb;document text;payment uuid;refund uuid;p public.payment_operations;r public.refunds;
BEGIN
  IF NEW.scope_kind<>'ORGANIZATION' OR NEW.environment<>'SANDBOX' OR NEW.schema_version<>1 THEN RETURN NEW; END IF;
  kind:=CASE NEW.event_type WHEN 'PAYMENT_CREATED' THEN 'payment.created' WHEN 'PAYMENT_STATE_CHANGED' THEN 'payment.updated'
    WHEN 'PAYMENT_CAPTURE_CONFIRMED' THEN 'payment.captured' WHEN 'PAYMENT_FUNDING_CONFIRMED' THEN 'payment.funded'
    WHEN 'REFUND_REQUESTED' THEN 'refund.requested' WHEN 'REFUND_APPROVED' THEN 'refund.approved'
    WHEN 'REFUND_PROVIDER_RESULT' THEN 'refund.updated' WHEN 'REFUND_ACCOUNTING_RESULT' THEN 'refund.updated'
    WHEN 'REFUND_REQUEST_CANCELLED' THEN 'refund.cancelled' ELSE NULL END;
  IF kind IS NULL THEN RETURN NEW; END IF;
  payment:=NULLIF(NEW.payload->>'paymentId','')::uuid;
  refund:=NULLIF(NEW.payload->>'refundId','')::uuid;
  IF kind LIKE 'refund.%' THEN
    SELECT * INTO r FROM public.refunds WHERE id=COALESCE(refund,CASE WHEN NEW.aggregate_type='REFUND' THEN NEW.aggregate_id END)
      AND organization_id=NEW.organization_id AND environment=NEW.environment;
    IF NOT FOUND THEN RETURN NEW; END IF;
    refund:=r.id;payment:=r.payment_id;
  END IF;
  IF payment IS NULL AND NEW.aggregate_type='PAYMENT' THEN payment:=NEW.aggregate_id; END IF;
  SELECT * INTO p FROM public.payment_operations WHERE organization_id=NEW.organization_id AND environment=NEW.environment
    AND (payment_id=payment OR NEW.aggregate_type='PAYMENT_OPERATION' AND id=NEW.aggregate_id);
  IF NOT FOUND THEN RETURN NEW; END IF;
  payment:=p.payment_id;
  data:=jsonb_strip_nulls(jsonb_build_object('paymentId',payment,'refundId',refund,
    'status',COALESCE(NEW.payload->>'state',CASE kind WHEN 'payment.created' THEN 'CREATED' WHEN 'payment.captured' THEN 'SUCCEEDED' WHEN 'refund.requested' THEN 'REQUESTED' WHEN 'refund.approved' THEN 'APPROVED' WHEN 'refund.cancelled' THEN 'CANCELLED' END,CASE WHEN refund IS NULL THEN p.state ELSE r.status END),
    'amount',CASE WHEN refund IS NULL THEN p.amount::text ELSE r.amount::text END,'currency',p.currency,'merchantReference',p.merchant_reference,
    'reviewRequired',NEW.payload->'reviewRequired'));
  document:=jsonb_build_object('id',NEW.id,'type',kind,'schemaVersion',1,'organizationId',NEW.organization_id,'environment',NEW.environment,
    'createdAt',to_char(NEW.created_at AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
    'aggregateVersion',NEW.aggregate_version::text,'data',data)::text;
  INSERT INTO public.merchant_webhook_events(id,organization_id,environment,event_type,body,created_at) VALUES(NEW.id,NEW.organization_id,NEW.environment,kind,document,NEW.created_at);
  INSERT INTO public.merchant_webhook_deliveries(id,organization_id,environment,endpoint_id,event_id)
    SELECT gen_random_uuid(),NEW.organization_id,NEW.environment,e.id,NEW.id FROM public.merchant_webhook_endpoints e
      WHERE e.organization_id=NEW.organization_id AND e.environment=NEW.environment AND e.enabled AND kind=ANY(e.subscriptions)
      ON CONFLICT(endpoint_id,event_id) DO NOTHING;
  RETURN NEW;
END $$;
CREATE TRIGGER merchant_webhook_fanout AFTER INSERT ON outbox_events FOR EACH ROW EXECUTE FUNCTION merchant_webhook_fanout();
CREATE FUNCTION merchant_webhook_source_immutable() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
  IF EXISTS(SELECT 1 FROM public.merchant_webhook_events WHERE id=OLD.id) THEN RAISE EXCEPTION 'Immutable external event source' USING ERRCODE='23514'; END IF;
  IF TG_OP='DELETE' THEN RETURN OLD; END IF;RETURN NEW;
END $$;
CREATE TRIGGER merchant_webhook_source_immutable BEFORE UPDATE OR DELETE ON outbox_events FOR EACH ROW EXECUTE FUNCTION merchant_webhook_source_immutable();

CREATE FUNCTION merchant_webhook_claim(worker uuid)
RETURNS TABLE(delivery_id uuid,event_id uuid,endpoint_id uuid,organization_id uuid,environment text,url text,body text,
  ciphertext text,master_version integer,signing_version integer,lease_token uuid,fence bigint,service_grant_id uuid,grant_version bigint)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE g public.service_grants;e public.merchant_webhook_endpoints;d public.merchant_webhook_deliveries;k public.merchant_webhook_keys;
BEGIN
  IF NOT EXISTS(SELECT 1 FROM public.worker_assignments WHERE login_role=session_user AND service_id=worker) THEN RETURN; END IF;
  SELECT grants.* INTO g FROM public.merchant_webhook_workers w JOIN public.service_grants grants ON grants.id=w.service_grant_id
    JOIN public.organizations active_org ON active_org.id=w.organization_id AND active_org.status='ACTIVE'
    JOIN public.merchant_webhook_endpoints endpoints ON endpoints.organization_id=w.organization_id AND endpoints.environment=w.environment AND endpoints.enabled
    JOIN public.merchant_webhook_deliveries delivery ON delivery.endpoint_id=endpoints.id
    WHERE grants.service_id=worker AND grants.scope_kind='ORGANIZATION' AND grants.organization_id=w.organization_id AND grants.environment=w.environment
      AND grants.revoked_at IS NULL AND grants.expires_at>clock_timestamp() AND 'org:webhook:deliver'=ANY(grants.permissions)
      AND delivery.state IN ('PENDING','LEASED') AND delivery.next_attempt_at<=clock_timestamp()
      AND (delivery.state='PENDING' OR delivery.lease_until<=clock_timestamp())
    ORDER BY delivery.next_attempt_at,delivery.created_at,delivery.id LIMIT 1;
  IF NOT FOUND THEN RETURN; END IF;
  PERFORM 1 FROM public.organizations WHERE id=g.organization_id AND status='ACTIVE' FOR SHARE;
  IF NOT FOUND THEN RETURN; END IF;
  SELECT * INTO g FROM public.service_grants WHERE id=g.id FOR SHARE;
  IF g.service_id IS DISTINCT FROM worker OR g.scope_kind IS DISTINCT FROM 'ORGANIZATION'
    OR g.revoked_at IS NOT NULL OR g.expires_at<=clock_timestamp() OR NOT 'org:webhook:deliver'=ANY(g.permissions)
    OR NOT EXISTS(SELECT 1 FROM public.worker_assignments WHERE login_role=session_user AND service_id=worker)
    OR NOT EXISTS(SELECT 1 FROM public.merchant_webhook_workers w WHERE w.organization_id=g.organization_id AND w.environment=g.environment AND w.service_grant_id=g.id)
    THEN RETURN; END IF;
  SELECT endpoints.* INTO e FROM public.merchant_webhook_endpoints endpoints
    WHERE endpoints.organization_id=g.organization_id AND endpoints.environment=g.environment AND endpoints.enabled
      AND NOT EXISTS(SELECT 1 FROM public.merchant_webhook_deliveries busy WHERE busy.endpoint_id=endpoints.id AND busy.state='LEASED' AND busy.lease_until>clock_timestamp())
      AND EXISTS(SELECT 1 FROM public.merchant_webhook_deliveries due WHERE due.endpoint_id=endpoints.id AND due.state IN ('PENDING','LEASED')
        AND due.next_attempt_at<=clock_timestamp() AND (due.state='PENDING' OR due.lease_until<=clock_timestamp()))
    ORDER BY (SELECT min(due.next_attempt_at) FROM public.merchant_webhook_deliveries due WHERE due.endpoint_id=endpoints.id AND due.state IN ('PENDING','LEASED')),endpoints.id
    LIMIT 1 FOR UPDATE OF endpoints SKIP LOCKED;
  IF NOT FOUND THEN RETURN; END IF;
  SELECT delivery.* INTO d FROM public.merchant_webhook_deliveries delivery WHERE delivery.endpoint_id=e.id
    AND delivery.state IN ('PENDING','LEASED') AND delivery.next_attempt_at<=clock_timestamp()
    AND (delivery.state='PENDING' OR delivery.lease_until<=clock_timestamp())
    ORDER BY delivery.next_attempt_at,delivery.created_at,delivery.id LIMIT 1 FOR UPDATE SKIP LOCKED;
  IF NOT FOUND THEN RETURN; END IF;
  IF d.state='LEASED' THEN
    INSERT INTO public.merchant_webhook_attempts(id,delivery_id,fence,signing_version,started_at,error_code,outcome,service_grant_id,grant_version,service_id)
      VALUES(gen_random_uuid(),d.id,d.fence,d.signing_version,d.lease_until-interval '30 seconds','LEASE_EXPIRED','RETRY',d.service_grant_id,d.grant_version,
        d.service_id) ON CONFLICT(delivery_id,fence) DO NOTHING;
  END IF;
  IF d.attempt_count>=8 THEN
    UPDATE public.merchant_webhook_deliveries SET state='DEAD',lease_token=NULL,lease_until=NULL,last_error_code='ATTEMPTS_EXHAUSTED' WHERE id=d.id;
    RETURN;
  END IF;
  SELECT * INTO STRICT k FROM public.merchant_webhook_keys WHERE merchant_webhook_keys.endpoint_id=e.id AND merchant_webhook_keys.signing_version=e.signing_version;
  UPDATE public.merchant_webhook_deliveries delivery SET state='LEASED',attempt_count=attempt_count+1,lease_token=gen_random_uuid(),
    lease_until=clock_timestamp()+interval '30 seconds',fence=delivery.fence+1,signing_version=e.signing_version,service_grant_id=g.id,grant_version=g.version,service_id=worker
    WHERE id=d.id RETURNING * INTO d;
  RETURN QUERY SELECT d.id,d.event_id,e.id,e.organization_id,e.environment::text,e.url,events.body,k.ciphertext,k.master_version,k.signing_version,
    d.lease_token,d.fence,g.id,g.version FROM public.merchant_webhook_events events WHERE events.id=d.event_id;
END $$;

CREATE FUNCTION merchant_webhook_finish(worker uuid,target uuid,token uuid,claim_fence bigint,http_status integer,error_code text,retry_seconds integer) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE d public.merchant_webhook_deliveries;e public.merchant_webhook_endpoints;g public.service_grants;outcome text;delay integer;
BEGIN
  IF NOT EXISTS(SELECT 1 FROM public.worker_assignments WHERE login_role=session_user AND service_id=worker) THEN RETURN false; END IF;
  IF http_status IS NOT NULL AND http_status NOT BETWEEN 100 AND 599 OR error_code IS NOT NULL AND error_code !~ '^[A-Z0-9_]{1,80}$'
    OR retry_seconds IS NULL OR retry_seconds NOT BETWEEN 0 AND 3600 THEN RAISE EXCEPTION 'Invalid delivery result' USING ERRCODE='22023'; END IF;
  SELECT * INTO d FROM public.merchant_webhook_deliveries WHERE id=target;
  IF NOT FOUND THEN RETURN false; END IF;
  PERFORM 1 FROM public.organizations WHERE id=d.organization_id AND status='ACTIVE' FOR SHARE;
  IF NOT FOUND THEN RETURN false; END IF;
  SELECT * INTO g FROM public.service_grants WHERE id=d.service_grant_id FOR SHARE;
  IF NOT FOUND OR d.service_id IS DISTINCT FROM worker OR g.service_id<>worker OR g.scope_kind<>'ORGANIZATION' OR g.organization_id<>d.organization_id OR g.environment<>d.environment
    OR g.version<>d.grant_version OR g.revoked_at IS NOT NULL OR g.expires_at<=clock_timestamp() OR NOT 'org:webhook:deliver'=ANY(g.permissions)
    OR NOT EXISTS(SELECT 1 FROM public.merchant_webhook_workers WHERE organization_id=d.organization_id AND environment=d.environment AND service_grant_id=g.id)
    THEN RETURN false; END IF;
  SELECT * INTO e FROM public.merchant_webhook_endpoints WHERE id=d.endpoint_id FOR UPDATE;
  SELECT * INTO STRICT d FROM public.merchant_webhook_deliveries WHERE id=target FOR UPDATE;
  IF d.state<>'LEASED' OR d.lease_token IS DISTINCT FROM token OR d.fence IS DISTINCT FROM claim_fence OR d.lease_until<=clock_timestamp() THEN RETURN false; END IF;
  outcome:=CASE WHEN http_status BETWEEN 200 AND 299 AND error_code IS NULL THEN 'SUCCEEDED'
    WHEN error_code IN ('DESTINATION_BLOCKED','REDIRECT_BLOCKED','INVALID_HTTP_RESPONSE','KEY_UNAVAILABLE') OR http_status BETWEEN 300 AND 499 AND http_status NOT IN (408,425,429) OR d.attempt_count>=8 THEN 'DEAD' ELSE 'RETRY' END;
  delay:=GREATEST(retry_seconds,LEAST(3600,(5*power(2,LEAST(d.attempt_count,9)))::integer+(random()*5)::integer));
  INSERT INTO public.merchant_webhook_attempts(id,delivery_id,fence,signing_version,started_at,http_status,error_code,outcome,service_grant_id,grant_version,service_id)
    VALUES(gen_random_uuid(),d.id,d.fence,d.signing_version,d.lease_until-interval '30 seconds',http_status,error_code,outcome,d.service_grant_id,d.grant_version,worker);
  UPDATE public.merchant_webhook_deliveries SET state=CASE outcome WHEN 'RETRY' THEN 'PENDING' ELSE outcome END,
    lease_token=NULL,lease_until=NULL,last_status=http_status,last_error_code=error_code,
    delivered_at=CASE WHEN outcome='SUCCEEDED' THEN clock_timestamp() ELSE delivered_at END,next_attempt_at=clock_timestamp()+make_interval(secs=>delay) WHERE id=d.id;
  INSERT INTO public.audit_log(id,scope_kind,scope_id,organization_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id,causation_id)
    VALUES(gen_random_uuid(),'ORGANIZATION',d.organization_id,d.organization_id,d.environment,d.id,'MERCHANT_WEBHOOK_ATTEMPT',outcome,'SERVICE',worker,d.id::text,d.event_id::text);
  RETURN true;
END $$;
CREATE FUNCTION merchant_webhook_current(worker uuid,target uuid,token uuid,claim_fence bigint) RETURNS boolean
LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT EXISTS(SELECT 1 FROM public.merchant_webhook_deliveries d
    JOIN public.merchant_webhook_endpoints e ON e.id=d.endpoint_id JOIN public.organizations org ON org.id=d.organization_id
    JOIN public.merchant_webhook_workers w ON w.organization_id=d.organization_id AND w.environment=d.environment
    JOIN public.service_grants g ON g.id=w.service_grant_id AND g.id=d.service_grant_id
    WHERE d.id=target AND d.state='LEASED' AND d.lease_token=token AND d.fence=claim_fence AND d.lease_until>clock_timestamp()
      AND e.enabled AND org.status='ACTIVE' AND d.service_id=worker AND g.service_id=worker AND g.scope_kind='ORGANIZATION'
      AND g.organization_id=d.organization_id AND g.environment=d.environment AND g.version=d.grant_version
      AND g.revoked_at IS NULL AND g.expires_at>clock_timestamp() AND 'org:webhook:deliver'=ANY(g.permissions)
      AND EXISTS(SELECT 1 FROM public.worker_assignments WHERE login_role=session_user AND service_id=worker))
$$;
REVOKE ALL ON FUNCTION merchant_webhook_immutable(),merchant_webhook_manager(),merchant_webhook_create(uuid,text,text[],text,integer),
  merchant_webhook_configure(uuid,bigint,boolean,text,integer),merchant_webhook_replay(uuid),merchant_webhook_fanout(),merchant_webhook_source_immutable(),
  merchant_webhook_claim(uuid),merchant_webhook_current(uuid,uuid,uuid,bigint),merchant_webhook_finish(uuid,uuid,uuid,bigint,integer,text,integer) FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION merchant_webhook_create(uuid,text,text[],text,integer),merchant_webhook_configure(uuid,bigint,boolean,text,integer),merchant_webhook_replay(uuid) TO app_user;
GRANT EXECUTE ON FUNCTION merchant_webhook_claim(uuid),merchant_webhook_current(uuid,uuid,uuid,bigint),merchant_webhook_finish(uuid,uuid,uuid,bigint,integer,text,integer) TO app_worker;
