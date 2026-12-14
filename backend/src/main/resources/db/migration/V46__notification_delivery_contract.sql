ALTER TABLE notifications ALTER COLUMN message TYPE varchar(2000);
ALTER TABLE notifications ADD CONSTRAINT ck_notification_message
  CHECK(length(btrim(message)) BETWEEN 1 AND 2000);

CREATE OR REPLACE FUNCTION deliver_notification(event uuid,recipient uuid,message text) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE org uuid := NULLIF(current_setting('app.organization_id',true),'')::uuid;
        env text := current_setting('app.environment',true);
        affected integer; existing_message text;
BEGIN
  IF message IS NULL OR length(btrim(message)) NOT BETWEEN 1 AND 2000 THEN
    RAISE EXCEPTION 'Invalid notification message' USING ERRCODE='22023'; END IF;
  IF current_setting('app.actor_kind',true) IS DISTINCT FROM 'SERVICE'
    OR public.tenant_allowed(org,env,'org:notification:deliver') IS NOT TRUE
    OR NOT EXISTS (SELECT 1 FROM public.organization_memberships m WHERE m.organization_id=org AND m.user_id=recipient AND m.status='ACTIVE')
    OR NOT EXISTS (SELECT 1 FROM public.outbox_events e WHERE e.id=event AND e.scope_kind='ORGANIZATION' AND e.scope_id=org AND e.environment=env)
  THEN RAISE EXCEPTION 'Notification delivery denied' USING ERRCODE='42501'; END IF;
  INSERT INTO public.notifications(id,organization_id,environment,recipient_id,event_id,message)
    VALUES(gen_random_uuid(),org,env,recipient,event,message)
    ON CONFLICT(organization_id,environment,event_id,recipient_id) DO NOTHING;
  GET DIAGNOSTICS affected=ROW_COUNT;
  IF affected=0 THEN
    SELECT n.message INTO existing_message FROM public.notifications n
      WHERE n.organization_id=org AND n.environment=env AND n.event_id=event AND n.recipient_id=recipient;
    IF existing_message IS DISTINCT FROM message THEN
      RAISE EXCEPTION 'Notification delivery content conflict' USING ERRCODE='23505';
    END IF;
  END IF;
  RETURN affected=1;
END $$;
