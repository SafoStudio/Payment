-- Internal intake storage only. No HTTP endpoint, credentials, grants or worker is provisioned.
-- The caller must authenticate the original delivery before supplying normalized evidence.
CREATE TABLE provider_event_inbox (
  id uuid PRIMARY KEY,
  platform_entity_id uuid NOT NULL,
  environment varchar(8) NOT NULL,
  provider_account_id uuid NOT NULL,
  provider_event_id varchar(255) NOT NULL CHECK(btrim(provider_event_id)<>''),
  event_type varchar(255) NOT NULL CHECK(btrim(event_type)<>''),
  object_reference varchar(255),
  provider_operation_id uuid,
  operation varchar(6) CHECK(operation IN ('SALE','REFUND')),
  outcome varchar(24),
  result_reference varchar(255),
  diagnostic_code varchar(80),
  first_payload_hash varchar(64) NOT NULL CHECK(first_payload_hash ~ '^[0-9a-f]{64}$'),
  status varchar(16) NOT NULL CHECK(status IN ('RECEIVED','QUARANTINED')),
  quarantine_reason varchar(40) CHECK(quarantine_reason IN ('UNSUPPORTED_EVENT','EVENT_ID_CONFLICT')),
  received_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  last_received_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  delivery_count bigint NOT NULL DEFAULT 1 CHECK(delivery_count>0),
  FOREIGN KEY(platform_entity_id,environment,provider_account_id)
    REFERENCES provider_accounts(platform_entity_id,environment,id),
  UNIQUE(provider_account_id,provider_event_id),
  CHECK((status='RECEIVED' AND quarantine_reason IS NULL) OR (status='QUARANTINED' AND quarantine_reason IS NOT NULL)),
  CHECK((operation IS NULL AND outcome IS NULL AND result_reference IS NULL AND diagnostic_code IS NULL)
    OR (operation IS NOT NULL AND outcome IS NOT NULL AND outcome IN ('CONFIRMED_SUCCESS','FINAL_DECLINE','PENDING','CUSTOMER_ACTION'))),
  CHECK(outcome IS DISTINCT FROM 'CONFIRMED_SUCCESS' OR result_reference IS NOT NULL),
  CHECK(outcome IS DISTINCT FROM 'FINAL_DECLINE' OR diagnostic_code IS NOT NULL),
  CHECK(diagnostic_code IS NULL OR diagnostic_code ~ '^[A-Z0-9_]{1,80}$'),
  CHECK(object_reference IS NULL OR btrim(object_reference)<>''),
  CHECK(result_reference IS NULL OR btrim(result_reference)<>'')
);
CREATE INDEX ix_provider_inbox_pending ON provider_event_inbox(platform_entity_id,environment,received_at,id)
  WHERE status='RECEIVED';
CREATE FUNCTION provider_inbox_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP='DELETE' THEN RAISE EXCEPTION 'Immutable provider event' USING ERRCODE='23514'; END IF;
  IF (to_jsonb(NEW)-ARRAY['status','quarantine_reason','last_received_at','delivery_count'])
    IS DISTINCT FROM (to_jsonb(OLD)-ARRAY['status','quarantine_reason','last_received_at','delivery_count'])
    OR NEW.delivery_count<OLD.delivery_count OR NEW.last_received_at<OLD.last_received_at
    OR (OLD.status='QUARANTINED' AND NEW.status<>'QUARANTINED')
    THEN RAISE EXCEPTION 'Immutable provider event' USING ERRCODE='23514'; END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER provider_inbox_immutable BEFORE UPDATE OR DELETE ON provider_event_inbox
  FOR EACH ROW EXECUTE FUNCTION provider_inbox_immutable();
ALTER TABLE provider_event_inbox ENABLE ROW LEVEL SECURITY;
ALTER TABLE provider_event_inbox FORCE ROW LEVEL SECURITY;
CREATE POLICY provider_inbox_read ON provider_event_inbox FOR SELECT USING (
  current_setting('app.actor_kind',true)='SERVICE'
  AND platform_allowed(platform_entity_id,environment,'platform:provider_event:ingest'));
GRANT SELECT ON provider_event_inbox TO app_user;

CREATE FUNCTION provider_event_receive(account uuid,event_id text,event_type text,object_ref text,operation_key uuid,
  operation text,outcome text,result_ref text,error_code text,payload_hash text) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE root public.provider_accounts; g public.service_grants; existing public.provider_event_inbox; result uuid;
BEGIN
  SELECT * INTO g FROM public.service_grants
    WHERE id=NULLIF(current_setting('app.service_grant_id',true),'')::uuid FOR SHARE;
  SELECT * INTO root FROM public.provider_accounts WHERE id=account FOR SHARE;
  IF NOT FOUND OR current_setting('app.actor_kind',true) IS DISTINCT FROM 'SERVICE'
    OR g.id IS NULL OR g.revoked_at IS NOT NULL OR g.expires_at<=clock_timestamp()
    OR public.platform_allowed(root.platform_entity_id,root.environment,'platform:provider_event:ingest') IS NOT TRUE
    THEN RAISE EXCEPTION 'Provider event intake denied' USING ERRCODE='42501'; END IF;
  IF event_id IS NULL OR btrim(event_id)='' OR length(event_id)>255
    OR event_type IS NULL OR btrim(event_type)='' OR length(event_type)>255
    OR payload_hash IS NULL OR payload_hash !~ '^[0-9a-f]{64}$'
    OR (object_ref IS NOT NULL AND (btrim(object_ref)='' OR length(object_ref)>255))
    OR (result_ref IS NOT NULL AND (btrim(result_ref)='' OR length(result_ref)>255))
    OR (error_code IS NOT NULL AND error_code !~ '^[A-Z0-9_]{1,80}$')
    OR ((operation IS NULL) IS DISTINCT FROM (outcome IS NULL))
    OR (operation IS NULL AND (result_ref IS NOT NULL OR error_code IS NOT NULL))
    OR (operation IS NOT NULL AND (operation NOT IN ('SALE','REFUND') OR outcome NOT IN ('CONFIRMED_SUCCESS','FINAL_DECLINE','PENDING','CUSTOMER_ACTION')))
    OR (outcome='CONFIRMED_SUCCESS' AND result_ref IS NULL)
    OR (outcome='FINAL_DECLINE' AND error_code IS NULL)
    THEN RAISE EXCEPTION 'Invalid normalized provider event' USING ERRCODE='22023'; END IF;
  result:=gen_random_uuid();
  INSERT INTO public.provider_event_inbox(id,platform_entity_id,environment,provider_account_id,provider_event_id,
    event_type,object_reference,provider_operation_id,operation,outcome,result_reference,diagnostic_code,first_payload_hash,status,quarantine_reason)
    VALUES(result,root.platform_entity_id,root.environment,root.id,event_id,event_type,object_ref,operation_key,operation,outcome,result_ref,error_code,payload_hash,
      CASE WHEN operation IS NULL THEN 'QUARANTINED' ELSE 'RECEIVED' END,
      CASE WHEN operation IS NULL THEN 'UNSUPPORTED_EVENT' ELSE NULL END)
    ON CONFLICT(provider_account_id,provider_event_id) DO NOTHING;
  SELECT * INTO existing FROM public.provider_event_inbox
    WHERE provider_account_id=account AND provider_event_id=event_id FOR UPDATE;
  IF existing.id<>result THEN
    -- Delivery signatures/timestamps/serialization can change on retry. Compare normalized facts,
    -- not raw byte hashes. Never overwrite the first evidence with a conflicting delivery.
    UPDATE public.provider_event_inbox SET delivery_count=delivery_count+1,last_received_at=clock_timestamp(),
      status=CASE WHEN (existing.event_type,existing.object_reference,existing.provider_operation_id,existing.operation,existing.outcome,existing.result_reference,existing.diagnostic_code)
        IS DISTINCT FROM ($3,$4,$5,$6,$7,$8,$9) THEN 'QUARANTINED' ELSE status END,
      quarantine_reason=CASE WHEN (existing.event_type,existing.object_reference,existing.provider_operation_id,existing.operation,existing.outcome,existing.result_reference,existing.diagnostic_code)
        IS DISTINCT FROM ($3,$4,$5,$6,$7,$8,$9) THEN 'EVENT_ID_CONFLICT' ELSE quarantine_reason END
      WHERE id=existing.id;
  END IF;
  IF g.expires_at<=clock_timestamp() THEN RAISE EXCEPTION 'Intake authority expired' USING ERRCODE='42501'; END IF;
  RETURN existing.id;
END $$;
REVOKE ALL ON FUNCTION provider_event_receive(uuid,text,text,text,uuid,text,text,text,text,text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION provider_event_receive(uuid,text,text,text,uuid,text,text,text,text,text) TO app_user;
