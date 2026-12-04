-- Forward fix: conflict inference must not collide with the claim output parameters.
CREATE OR REPLACE FUNCTION merchant_webhook_claim(worker uuid)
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
        d.service_id) ON CONFLICT ON CONSTRAINT merchant_webhook_attempts_delivery_id_fence_key DO NOTHING;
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
