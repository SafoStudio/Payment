-- Authenticated callbacks are query hints, not sufficient monetary evidence.
-- No endpoint, scheduler, worker assignment or service grant is enabled here.
ALTER TABLE provider_event_inbox DROP CONSTRAINT provider_event_inbox_status_check;
ALTER TABLE provider_event_inbox DROP CONSTRAINT provider_event_inbox_quarantine_reason_check;
ALTER TABLE provider_event_inbox ADD CHECK(status IN ('RECEIVED','RETRY','ROUTED','QUARANTINED'));
ALTER TABLE provider_event_inbox ADD CHECK(quarantine_reason IN (
  'UNSUPPORTED_EVENT','EVENT_ID_CONFLICT','UNKNOWN_OPERATION','AMBIGUOUS_OPERATION',
  'REFERENCE_CONFLICT','CONFLICTING_FINAL_OUTCOME','NOT_DISPATCHED','EXECUTION_QUARANTINED',
  'ROUTING_RETRY_EXHAUSTED'));
-- Replace the original status/reason consistency check without depending on its generated name.
DO $$ DECLARE constraint_name text;
BEGIN
  SELECT conname INTO STRICT constraint_name FROM pg_constraint
    WHERE conrelid='provider_event_inbox'::regclass AND contype='c'
      AND pg_get_constraintdef(oid) LIKE '%status%RECEIVED%quarantine_reason%';
  EXECUTE format('ALTER TABLE provider_event_inbox DROP CONSTRAINT %I',constraint_name);
END $$;
ALTER TABLE provider_event_inbox ADD CHECK((status='QUARANTINED')=(quarantine_reason IS NOT NULL));
ALTER TABLE provider_event_inbox ADD COLUMN processing_attempts integer NOT NULL DEFAULT 0 CHECK(processing_attempts BETWEEN 0 AND 10);
ALTER TABLE provider_event_inbox ADD COLUMN next_attempt_at timestamptz NOT NULL DEFAULT clock_timestamp();
ALTER TABLE provider_event_inbox ADD COLUMN last_processing_code varchar(40);
ALTER TABLE provider_event_inbox ADD COLUMN routed_task_id uuid REFERENCES worker_tasks(id);
ALTER TABLE provider_event_inbox ADD COLUMN routing_result varchar(24) CHECK(routing_result IN ('QUERY_SCHEDULED','ALREADY_FINAL'));
ALTER TABLE provider_event_inbox ADD CHECK(status<>'ROUTED' OR (routed_task_id IS NOT NULL AND routing_result IS NOT NULL));
DROP INDEX ix_provider_inbox_pending;
CREATE INDEX ix_provider_inbox_pending ON provider_event_inbox(platform_entity_id,environment,next_attempt_at,received_at,id)
  WHERE status IN ('RECEIVED','RETRY');
CREATE INDEX ix_provider_attempt_remote_ref ON provider_attempts(provider_account_id,provider_reference) WHERE provider_reference IS NOT NULL;
CREATE INDEX ix_refund_attempt_remote_ref ON refund_provider_attempts(provider_account_id,provider_reference) WHERE provider_reference IS NOT NULL;

CREATE OR REPLACE FUNCTION provider_inbox_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP='DELETE' THEN RAISE EXCEPTION 'Immutable provider event' USING ERRCODE='23514'; END IF;
  IF (to_jsonb(NEW)-ARRAY['status','quarantine_reason','last_received_at','delivery_count',
      'processing_attempts','next_attempt_at','last_processing_code','routed_task_id','routing_result'])
    IS DISTINCT FROM (to_jsonb(OLD)-ARRAY['status','quarantine_reason','last_received_at','delivery_count',
      'processing_attempts','next_attempt_at','last_processing_code','routed_task_id','routing_result'])
    OR NEW.delivery_count<OLD.delivery_count OR NEW.last_received_at<OLD.last_received_at
    OR NEW.processing_attempts<OLD.processing_attempts
    OR (OLD.status='QUARANTINED' AND NEW.status<>'QUARANTINED')
    OR (OLD.routed_task_id IS NOT NULL AND (NEW.routed_task_id,NEW.routing_result) IS DISTINCT FROM (OLD.routed_task_id,OLD.routing_result))
    THEN RAISE EXCEPTION 'Immutable provider event' USING ERRCODE='23514'; END IF;
  RETURN NEW;
END $$;
DROP POLICY provider_inbox_read ON provider_event_inbox;
CREATE POLICY provider_inbox_read ON provider_event_inbox FOR SELECT USING (
  current_setting('app.actor_kind',true)='SERVICE'
  AND (platform_allowed(platform_entity_id,environment,'platform:provider_event:ingest')
    OR platform_allowed(platform_entity_id,environment,'platform:provider_event:process')));

CREATE FUNCTION provider_inbox_authorize(permission text) RETURNS service_grants
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE g public.service_grants;
BEGIN
  SELECT * INTO g FROM public.service_grants
    WHERE id=NULLIF(current_setting('app.service_grant_id',true),'')::uuid FOR SHARE;
  IF g.id IS NULL OR current_setting('app.actor_kind',true) IS DISTINCT FROM 'SERVICE'
    OR g.revoked_at IS NOT NULL OR g.expires_at<=clock_timestamp()
    OR public.platform_allowed(g.platform_entity_id,g.environment,permission) IS NOT TRUE
    THEN RAISE EXCEPTION 'Current scoped inbox service required' USING ERRCODE='42501'; END IF;
  RETURN g;
END $$;

-- Only the definer routing commands read this view. An account or charge reference alone must
-- never match a refund on the original SALE: operation kind and exact root account are mandatory.
CREATE VIEW provider_inbox_targets AS
  SELECT a.id AS attempt_id,a.operation_id,a.provider_account_id,a.platform_entity_id,a.environment,
    a.provider_operation_id,a.provider_reference,a.first_dispatched_at,a.state,'SALE'::text AS operation
    FROM provider_attempts a
  UNION ALL
  SELECT a.id,a.operation_id,a.provider_account_id,a.platform_entity_id,a.environment,
    a.provider_operation_id,a.provider_reference,a.first_dispatched_at,a.state,'REFUND'::text
    FROM refund_provider_attempts a;

CREATE FUNCTION provider_event_defer(receipt uuid,code text) RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE result text;
BEGIN
  UPDATE public.provider_event_inbox SET
    status=CASE WHEN processing_attempts>=10 THEN 'QUARANTINED' ELSE 'RETRY' END,
    quarantine_reason=CASE WHEN processing_attempts>=10 THEN 'ROUTING_RETRY_EXHAUSTED' ELSE NULL END,
    last_processing_code=code,next_attempt_at=clock_timestamp()+interval '30 seconds'
    WHERE id=receipt RETURNING status INTO result;
  PERFORM public.provider_inbox_authorize('platform:provider_event:process');
  RETURN result;
END $$;

CREATE FUNCTION provider_event_route(receipt uuid) RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE g public.service_grants;e public.provider_event_inbox;t public.worker_tasks;target record;
  candidate_count integer;target_operation uuid;reason text;transition jsonb;
BEGIN
  g:=public.provider_inbox_authorize('platform:provider_event:process');
  SELECT * INTO e FROM public.provider_event_inbox WHERE id=receipt
    AND platform_entity_id=g.platform_entity_id AND environment=g.environment FOR UPDATE;
  IF NOT FOUND THEN RAISE EXCEPTION 'Inbox receipt unavailable' USING ERRCODE='42501'; END IF;
  IF e.status IN ('ROUTED','QUARANTINED') OR e.next_attempt_at>clock_timestamp() THEN RETURN e.status; END IF;
  UPDATE public.provider_event_inbox SET processing_attempts=processing_attempts+1 WHERE id=e.id;
  SELECT count(*),(array_agg(x.operation_id))[1] INTO candidate_count,target_operation
    FROM public.provider_inbox_targets x WHERE x.provider_account_id=e.provider_account_id
      AND x.platform_entity_id=e.platform_entity_id AND x.environment=e.environment AND x.operation=e.operation
      AND CASE WHEN e.provider_operation_id IS NOT NULL THEN x.provider_operation_id=e.provider_operation_id
        ELSE x.provider_reference=COALESCE(e.result_reference,e.object_reference) END;
  IF candidate_count=0 THEN RETURN public.provider_event_defer(e.id,'UNKNOWN_OPERATION'); END IF;
  IF candidate_count>1 THEN reason:='AMBIGUOUS_OPERATION';
  ELSE
    -- SKIP LOCKED avoids waiting on an active result transaction. A live/expired lease is left
    -- intact; only its owner or the existing reclaim mechanism may change that execution.
    SELECT * INTO t FROM public.worker_tasks WHERE aggregate_id=target_operation
      AND task_kind='SAGA' AND task_type=CASE e.operation WHEN 'SALE' THEN 'PAYMENT_EXECUTE' ELSE 'REFUND_EXECUTE' END
      AND scope_kind='PLATFORM' AND platform_entity_id=e.platform_entity_id AND environment=e.environment
      FOR UPDATE SKIP LOCKED;
    IF NOT FOUND OR t.status='LEASED' THEN RETURN public.provider_event_defer(e.id,'EXECUTION_BUSY'); END IF;
    IF e.operation='SALE' THEN
      PERFORM 1 FROM public.payment_operations WHERE id=target_operation FOR UPDATE;
      PERFORM 1 FROM public.provider_attempts WHERE provider_attempts.operation_id=target_operation FOR UPDATE;
    ELSE
      -- Preserve the execution worker's task -> book -> payment -> refund -> operation -> attempt order.
      PERFORM 1 FROM public.books b JOIN public.refund_operations o ON o.platform_entity_id=b.platform_entity_id
        AND o.environment=b.environment AND o.currency=b.currency WHERE o.id=target_operation FOR UPDATE OF b;
      PERFORM 1 FROM public.payments p JOIN public.refund_operations o ON o.payment_id=p.id WHERE o.id=target_operation FOR UPDATE OF p;
      PERFORM 1 FROM public.refunds r JOIN public.refund_operations o ON o.refund_id=r.id WHERE o.id=target_operation FOR UPDATE OF r;
      PERFORM 1 FROM public.refund_operations WHERE id=target_operation FOR UPDATE;
      PERFORM 1 FROM public.refund_provider_attempts WHERE refund_provider_attempts.operation_id=target_operation FOR UPDATE;
    END IF;
    SELECT * INTO STRICT target FROM public.provider_inbox_targets x WHERE x.operation_id=target_operation AND x.operation=e.operation;
    IF target.state<>'READY' THEN
      transition:=public.provider_transition(target.state,true,target.provider_reference,'QUERY',e.outcome,e.result_reference,e.diagnostic_code);
    END IF;
    reason:=CASE WHEN target.state='READY' THEN 'NOT_DISPATCHED'
      WHEN target.provider_reference IS NOT NULL AND e.result_reference IS NOT NULL AND target.provider_reference<>e.result_reference THEN 'REFERENCE_CONFLICT'
      WHEN NOT (transition->>'accepted')::boolean THEN 'CONFLICTING_FINAL_OUTCOME'
      WHEN t.status='DEAD' THEN 'EXECUTION_QUARANTINED' ELSE NULL END;
    IF reason IS NULL THEN
      IF target.state IN ('SUCCEEDED','DECLINED','REJECTED') OR t.status='DONE' THEN
        UPDATE public.provider_event_inbox SET status='ROUTED',routed_task_id=t.id,routing_result='ALREADY_FINAL',last_processing_code=NULL WHERE id=e.id;
      ELSE
        -- A verified hint prevents safe-resubmit even after a prior NOT_EXECUTED observation.
        -- It never supplies a capture/release/disbursement fact. The original query checks the
        -- original account, immutable source, live worker grant, capabilities and result fence.
        IF e.operation='SALE' THEN
          UPDATE public.provider_attempts SET state=CASE WHEN state IN ('IN_FLIGHT','RETRYABLE') THEN 'UNKNOWN' ELSE state END,
            provider_known=true,version=version+1 WHERE id=target.attempt_id;
        ELSE
          UPDATE public.refund_provider_attempts SET state=CASE WHEN state IN ('IN_FLIGHT','RETRYABLE') THEN 'UNKNOWN' ELSE state END,
            provider_known=true,version=version+1 WHERE id=target.attempt_id;
        END IF;
        UPDATE public.worker_tasks SET next_attempt_at=LEAST(next_attempt_at,clock_timestamp()) WHERE id=t.id;
        UPDATE public.provider_event_inbox SET status='ROUTED',routed_task_id=t.id,routing_result='QUERY_SCHEDULED',last_processing_code=NULL WHERE id=e.id;
      END IF;
    END IF;
  END IF;
  IF reason IS NOT NULL THEN
    UPDATE public.provider_event_inbox SET status='QUARANTINED',quarantine_reason=reason,last_processing_code=reason WHERE id=e.id;
    IF t.id IS NOT NULL AND t.status='PENDING' AND reason IN ('NOT_DISPATCHED','REFERENCE_CONFLICT','CONFLICTING_FINAL_OUTCOME') THEN
      -- Contradictory authenticated evidence freezes automatic execution. An explicit audited
      -- resume can query the same operation, but must never blindly submit its key again.
      IF target.state NOT IN ('SUCCEEDED','DECLINED','REJECTED') THEN
        IF e.operation='SALE' THEN
          UPDATE public.provider_attempts SET state=CASE WHEN state IN ('READY','RETRYABLE','IN_FLIGHT') THEN 'UNKNOWN' ELSE state END,
            provider_known=true,version=version+1 WHERE id=target.attempt_id;
        ELSE
          UPDATE public.refund_provider_attempts SET state=CASE WHEN state IN ('READY','RETRYABLE','IN_FLIGHT') THEN 'UNKNOWN' ELSE state END,
            provider_known=true,version=version+1 WHERE id=target.attempt_id;
        END IF;
      END IF;
      UPDATE public.worker_tasks SET status='DEAD',last_error_code='PROVIDER_EVENT_QUARANTINED',lease_token=NULL,lease_until=NULL WHERE id=t.id;
      IF e.operation='SALE' THEN
        UPDATE public.payment_operations SET review_required=true,last_error_code='PROVIDER_EVENT_QUARANTINED',version=version+1,updated_at=clock_timestamp() WHERE id=target_operation;
      ELSE
        UPDATE public.refund_operations SET review_required=true,last_error_code='PROVIDER_EVENT_QUARANTINED',version=version+1,updated_at=clock_timestamp() WHERE id=target_operation;
      END IF;
    END IF;
  END IF;
  -- Recheck wall-clock expiry after business locks, not just at statement start.
  PERFORM public.provider_inbox_authorize('platform:provider_event:process');
  INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    SELECT gen_random_uuid(),'PLATFORM',e.platform_entity_id,e.platform_entity_id,e.environment,e.id,'PROVIDER_EVENT_ROUTED',
      COALESCE(reason,routing_result),'SERVICE',g.service_id,current_setting('app.correlation_id',true)
      FROM public.provider_event_inbox WHERE id=e.id;
  RETURN CASE WHEN reason IS NULL THEN 'ROUTED' ELSE 'QUARANTINED' END;
END $$;

CREATE FUNCTION provider_event_route_next() RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE g public.service_grants;receipt uuid;
BEGIN
  g:=public.provider_inbox_authorize('platform:provider_event:process');
  SELECT id INTO receipt FROM public.provider_event_inbox WHERE platform_entity_id=g.platform_entity_id
    AND environment=g.environment AND status IN ('RECEIVED','RETRY') AND next_attempt_at<=clock_timestamp()
    ORDER BY next_attempt_at,received_at,id LIMIT 1 FOR UPDATE SKIP LOCKED;
  IF receipt IS NULL THEN RETURN NULL; END IF;
  PERFORM public.provider_event_route(receipt);
  RETURN receipt;
END $$;
REVOKE ALL ON FUNCTION provider_inbox_authorize(text),provider_event_defer(uuid,text),provider_event_route(uuid),provider_event_route_next()
  FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION provider_event_route(uuid),provider_event_route_next() TO app_user;
REVOKE ALL ON FUNCTION provider_inbox_immutable() FROM PUBLIC,app_user,app_worker;
