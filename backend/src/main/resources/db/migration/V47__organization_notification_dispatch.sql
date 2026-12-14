-- A template version is immutable once deployed. No version here accepts payload fields.
CREATE TABLE notification_templates (
  event_type text NOT NULL,
  schema_version integer NOT NULL,
  aggregate_type text NOT NULL,
  localization_key text NOT NULL UNIQUE,
  message varchar(2000) NOT NULL,
  recipient_roles text[] NOT NULL,
  PRIMARY KEY(event_type,schema_version)
);
INSERT INTO notification_templates VALUES
  ('PAYMENT_CAPTURE_CONFIRMED',1,'PAYMENT','notification.payment.captured.v1','Payment capture confirmed.',ARRAY['OWNER','ADMIN','FINANCE']),
  ('REFUND_REQUESTED',1,'REFUND','notification.refund.requested.v1','A refund was requested.',ARRAY['OWNER','ADMIN','FINANCE']),
  ('MEMBERSHIP_CHANGED',1,'AUDIT','notification.membership.changed.v1','An organization membership changed.',ARRAY['OWNER','ADMIN']),
  ('MERCHANT_API_KEY_REVOKED',1,'AUDIT','notification.security.keyRevoked.v1','A merchant API key was revoked.',ARRAY['OWNER']);

ALTER TABLE notifications ADD COLUMN template_key text REFERENCES notification_templates(localization_key);
DROP FUNCTION deliver_notification(uuid,uuid,text);

-- These actions already produce a transactional audit record. Use its ID for provenance
-- and never copy audit result text, member details or key material to the outbox.
CREATE FUNCTION notification_audit_event() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
  INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,
      aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,causation_id,payload)
    VALUES(gen_random_uuid(),'ORGANIZATION',NEW.organization_id,NEW.organization_id,NEW.environment,NEW.action,1,
      'AUDIT',NEW.id,0,NEW.actor_kind,NEW.actor_id,NEW.correlation_id,NEW.causation_id,'{}');
  RETURN NEW;
END $$;
CREATE TRIGGER notification_audit_event AFTER INSERT ON audit_log FOR EACH ROW
  WHEN (NEW.scope_kind='ORGANIZATION' AND NEW.action IN ('MEMBERSHIP_CHANGED','MERCHANT_API_KEY_REVOKED'))
  EXECUTE FUNCTION notification_audit_event();

CREATE TABLE notification_dispatch (
  event_id uuid PRIMARY KEY REFERENCES outbox_events(id) ON DELETE CASCADE,
  organization_id uuid NOT NULL,
  environment text NOT NULL,
  created_at timestamptz NOT NULL,
  state text NOT NULL DEFAULT 'PENDING' CHECK(state IN ('PENDING','DONE','IGNORED','DEAD')),
  failures integer NOT NULL DEFAULT 0,
  error_code text,
  next_attempt_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX notification_dispatch_due ON notification_dispatch(organization_id,environment,next_attempt_at,event_id)
  WHERE state='PENDING';

CREATE FUNCTION notification_enqueue() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
  INSERT INTO public.notification_dispatch(event_id,organization_id,environment,created_at)
    VALUES(NEW.id,NEW.organization_id,NEW.environment,NEW.created_at);
  RETURN NEW;
END $$;
CREATE TRIGGER notification_enqueue AFTER INSERT ON outbox_events FOR EACH ROW
  WHEN (NEW.scope_kind='ORGANIZATION') EXECUTE FUNCTION notification_enqueue();
INSERT INTO notification_dispatch(event_id,organization_id,environment,created_at)
  SELECT id,organization_id,environment,created_at FROM outbox_events WHERE scope_kind='ORGANIZATION';

CREATE FUNCTION process_notification(service uuid) RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE
  job public.notification_dispatch;
  event public.outbox_events;
  template public.notification_templates;
  recipient uuid;
  result_state text := 'DONE';
  failure text;
BEGIN
  IF NOT EXISTS (SELECT FROM public.worker_assignments WHERE login_role=session_user AND service_id=service FOR SHARE) THEN
    RAISE EXCEPTION 'Worker assignment required' USING ERRCODE='42501';
  END IF;
  SELECT d.* INTO job FROM public.notification_dispatch d
    JOIN public.service_grants g ON g.scope_kind='ORGANIZATION' AND g.organization_id=d.organization_id
      AND g.environment=d.environment AND g.service_id=service AND g.revoked_at IS NULL
      AND g.expires_at>statement_timestamp() AND 'org:notification:deliver'=ANY(g.permissions)
    WHERE d.state='PENDING' AND d.next_attempt_at<=statement_timestamp()
    ORDER BY d.next_attempt_at,d.event_id LIMIT 1 FOR UPDATE OF d SKIP LOCKED FOR SHARE OF g;
  IF NOT FOUND THEN RETURN 'IDLE'; END IF;

  BEGIN
    SELECT * INTO STRICT event FROM public.outbox_events WHERE id=job.event_id AND scope_kind='ORGANIZATION'
      AND scope_id=job.organization_id AND environment=job.environment;
    SELECT * INTO template FROM public.notification_templates WHERE event_type=event.event_type
      AND schema_version=event.schema_version AND aggregate_type=event.aggregate_type;
    IF NOT FOUND THEN
      result_state := 'IGNORED';
      failure := 'UNSUPPORTED_EVENT';
    ELSE
      FOR recipient IN
        SELECT m.user_id FROM public.organization_memberships m
          JOIN public.users u ON u.id=m.user_id JOIN public.organizations o ON o.id=m.organization_id
          WHERE m.organization_id=job.organization_id AND o.status='ACTIVE' AND m.status='ACTIVE'
            AND m.created_at<=event.created_at AND u.status='ACTIVE' AND u.email_verified_at IS NOT NULL
            AND m.role=ANY(template.recipient_roles)
          ORDER BY m.user_id FOR SHARE OF m,u,o
      LOOP
        INSERT INTO public.notifications(id,organization_id,environment,recipient_id,event_id,message,template_key)
          VALUES(gen_random_uuid(),job.organization_id,job.environment,recipient,event.id,template.message,template.localization_key)
          ON CONFLICT(organization_id,environment,event_id,recipient_id) DO NOTHING;
        IF NOT FOUND AND NOT EXISTS (
          SELECT FROM public.notifications n WHERE n.organization_id=job.organization_id AND n.environment=job.environment
            AND n.event_id=event.id AND n.recipient_id=recipient AND n.message=template.message AND n.template_key=template.localization_key
        ) THEN
          RAISE EXCEPTION 'Notification content conflict' USING ERRCODE='N0001';
        END IF;
      END LOOP;
    END IF;
  EXCEPTION
    WHEN SQLSTATE 'N0001' THEN
      result_state := 'DEAD';
      failure := 'CONTENT_CONFLICT';
    WHEN OTHERS THEN
      result_state := CASE WHEN job.failures+1>=6 THEN 'DEAD' ELSE 'PENDING' END;
      failure := 'DELIVERY_FAILED';
  END;
  UPDATE public.notification_dispatch SET state=result_state,error_code=failure,
    failures=failures+CASE WHEN result_state IN ('DEAD','PENDING') THEN 1 ELSE 0 END,
    next_attempt_at=CASE WHEN result_state='PENDING' THEN clock_timestamp()+make_interval(secs=>1 << job.failures)
                         ELSE next_attempt_at END
    WHERE event_id=job.event_id;
  RETURN result_state;
END $$;

CREATE FUNCTION notification_health_snapshot() RETURNS TABLE(metric text,value double precision)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT v.* FROM (
    SELECT count(*) FILTER(WHERE state='DEAD') AS dead,count(*) FILTER(WHERE state='IGNORED') AS ignored,
      COALESCE(sum(failures),0) AS failures,
      greatest(0,extract(epoch FROM statement_timestamp()-min(created_at) FILTER(WHERE state='PENDING'))) AS lag
    FROM public.notification_dispatch
  ) s CROSS JOIN LATERAL (VALUES ('notification_dead',dead::double precision),
    ('notification_ignored',ignored::double precision),('notification_failures',failures::double precision),
    ('notification_lag_seconds',lag::double precision)) v(metric,value)
$$;
REVOKE ALL ON notification_templates,notification_dispatch FROM PUBLIC,app_user,app_worker;
REVOKE ALL ON FUNCTION notification_audit_event(),notification_enqueue(),process_notification(uuid),
  notification_health_snapshot() FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION process_notification(uuid) TO app_worker;
GRANT EXECUTE ON FUNCTION notification_health_snapshot() TO app_user;
