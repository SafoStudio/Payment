CREATE TABLE settlement_import_requests (
 id uuid PRIMARY KEY, platform_entity_id uuid NOT NULL, environment text NOT NULL CHECK(environment='SANDBOX'),
 provider_account_id uuid NOT NULL, period_from bigint NOT NULL CHECK(period_from>=0), period_until bigint NOT NULL CHECK(period_until>period_from),
 state text NOT NULL DEFAULT 'REQUESTED' CHECK(state IN ('REQUESTED','IMPORTED')), requested_by uuid NOT NULL REFERENCES users(id),
 next_attempt_at timestamptz NOT NULL DEFAULT clock_timestamp(), created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 FOREIGN KEY(platform_entity_id,environment,provider_account_id) REFERENCES provider_accounts(platform_entity_id,environment,id)
);
ALTER TABLE treasury_recoveries ADD next_attempt_at timestamptz NOT NULL DEFAULT clock_timestamp();
ALTER TABLE reconciliation_cases ADD next_attempt_at timestamptz NOT NULL DEFAULT clock_timestamp();
ALTER TABLE settlement_reports ADD next_attempt_at timestamptz NOT NULL DEFAULT clock_timestamp();
CREATE FUNCTION settlement_request_import(account uuid, period_start bigint, period_end bigint, reference uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_finance(); previous public.settlement_import_requests;
BEGIN
 IF period_start IS NULL OR period_start<0 OR period_end IS NULL OR period_end<=period_start OR period_end>extract(epoch FROM clock_timestamp())*1000
 OR reference IS NULL OR NOT EXISTS(SELECT 1 FROM public.provider_accounts a JOIN public.providers p ON p.id=a.provider_id WHERE a.id=account AND a.platform_entity_id=entity
 AND a.environment='SANDBOX' AND p.adapter_key IN ('atlas-card-mock','river-bank-mock','orbit-wallet-mock','summit-pay-mock'))
 THEN RAISE EXCEPTION 'Closed period and sandbox source required' USING ERRCODE='22023'; END IF;
 INSERT INTO public.settlement_import_requests(id,platform_entity_id,environment,provider_account_id,period_from,period_until,requested_by)
 VALUES(reference,entity,'SANDBOX',account,period_start,period_end,public.execution_user()) ON CONFLICT DO NOTHING;
 SELECT * INTO STRICT previous FROM public.settlement_import_requests WHERE id=reference;
 IF (previous.platform_entity_id,previous.provider_account_id,previous.period_from,previous.period_until) IS DISTINCT FROM (entity,account,period_start,period_end)
 THEN RAISE EXCEPTION 'Report request reference conflict' USING ERRCODE='23505'; END IF;
 PERFORM public.treasury_audit(reference,'SETTLEMENT_IMPORT_REQUESTED'); RETURN reference;
END $$;
CREATE FUNCTION treasury_next(service uuid, grant_id uuid) RETURNS TABLE(item_id uuid,action text,platform_entity_id uuid,service_grant_id uuid,grant_version bigint,permissions text[],account_id uuid,period_from bigint,period_until bigint)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE g public.service_grants;
BEGIN
 IF session_user<>'app_worker' OR NOT EXISTS(SELECT 1 FROM public.worker_assignments a WHERE a.login_role=session_user AND a.service_id=service)
 THEN RAISE EXCEPTION 'Assigned queue login required' USING ERRCODE='42501'; END IF;
 SELECT * INTO g FROM public.service_grants WHERE id=grant_id AND service_id=service AND scope_kind='PLATFORM' AND environment='SANDBOX'
 AND revoked_at IS NULL AND expires_at>clock_timestamp() AND ARRAY['platform:treasury:execute','platform:ledger:post','platform:provider_secret:execute','platform:reconciliation:read']::text[]<@service_grants.permissions;
 IF NOT FOUND THEN RETURN; END IF;
 RETURN QUERY SELECT w.id,w.work,g.platform_entity_id,g.id,g.version,g.permissions,w.account,w.from_time,w.until_time FROM (
 SELECT p.id,CASE WHEN p.state='REQUESTED' AND p.approval_id IS NULL THEN 'PREPARE' WHEN p.state='REQUESTED' THEN 'RESERVE' ELSE 'EXECUTE' END AS work,
 p.provider_account_id AS account,NULL::bigint AS from_time,NULL::bigint AS until_time,p.next_attempt_at AS due,p.created_at
 FROM public.payout_requests p LEFT JOIN public.ledger_approvals a ON a.id=p.approval_id
 WHERE p.platform_entity_id=g.platform_entity_id AND p.environment='SANDBOX' AND NOT p.posted AND NOT p.review_required AND p.next_attempt_at<=clock_timestamp()
 AND (p.lease_until IS NULL OR p.lease_until<=clock_timestamp())
 AND ((p.state='REQUESTED' AND (p.approval_id IS NULL OR a.state='APPROVED')) OR p.state IN ('RESERVED','IN_FLIGHT','PENDING','UNKNOWN','SUCCEEDED','FAILED')
 OR (p.state='CANCELLED' AND EXISTS(SELECT 1 FROM public.ledger_reservations lr WHERE lr.id=p.approval_id)))
 UNION ALL SELECT r.id,'IMPORT',r.provider_account_id,r.period_from,r.period_until,r.next_attempt_at,r.created_at FROM public.settlement_import_requests r
 WHERE r.platform_entity_id=g.platform_entity_id AND r.environment='SANDBOX' AND r.state='REQUESTED' AND r.next_attempt_at<=clock_timestamp()
 UNION ALL SELECT r.id,'RECOVERY',r.provider_account_id,NULL,NULL,r.next_attempt_at,r.created_at FROM public.treasury_recoveries r
 WHERE r.platform_entity_id=g.platform_entity_id AND r.environment='SANDBOX' AND r.state='APPROVED' AND r.next_attempt_at<=clock_timestamp()
 UNION ALL SELECT c.id,'REPAIR',NULL::uuid,NULL,NULL,c.next_attempt_at,c.created_at FROM public.reconciliation_cases c
 WHERE c.platform_entity_id=g.platform_entity_id AND c.environment='SANDBOX' AND c.state='REPAIR_REQUESTED' AND c.code<>'FUNDING_MISSING' AND c.next_attempt_at<=clock_timestamp()
 UNION ALL SELECT c.id,'REFRESH',NULL::uuid,NULL,NULL,c.next_attempt_at,c.created_at FROM public.reconciliation_cases c
 WHERE c.platform_entity_id=g.platform_entity_id AND c.environment='SANDBOX' AND c.state='REVIEWED' AND c.code IN ('STATUS_MISMATCH','UNPOSTED_SUCCESS','UNKNOWN','FUNDING_MISSING') AND c.next_attempt_at<=clock_timestamp()
 UNION ALL SELECT r.id,'FUND',r.provider_account_id,NULL,NULL,r.next_attempt_at,r.created_at FROM public.settlement_reports r
 WHERE r.platform_entity_id=g.platform_entity_id AND r.environment='SANDBOX' AND r.state='APPROVED' AND r.next_attempt_at<=clock_timestamp()
 AND EXISTS(SELECT 1 FROM public.settlement_lines l WHERE l.report_id=r.id AND l.kind='SALE' AND l.outcome='CONFIRMED_SUCCESS' AND l.funding_journal_id IS NULL)
 ) w ORDER BY w.due,w.created_at,w.id LIMIT 1;
END $$;
CREATE FUNCTION treasury_import_complete(report uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_service();
BEGIN
 IF NOT EXISTS(SELECT 1 FROM public.settlement_reports WHERE id=report AND platform_entity_id=entity AND state<>'IMPORTING') THEN RAISE EXCEPTION 'Complete report required' USING ERRCODE='23514'; END IF;
 UPDATE public.settlement_import_requests SET state='IMPORTED' WHERE id=report AND platform_entity_id=entity AND environment='SANDBOX'; RETURN report;
END $$;
CREATE FUNCTION treasury_defer(item uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_service();
BEGIN
 UPDATE public.payout_requests SET next_attempt_at=clock_timestamp()+interval '1 minute' WHERE id=item AND platform_entity_id=entity AND environment='SANDBOX' AND NOT posted;
 UPDATE public.settlement_import_requests SET next_attempt_at=clock_timestamp()+interval '1 minute' WHERE id=item AND platform_entity_id=entity AND environment='SANDBOX' AND state='REQUESTED';
 UPDATE public.treasury_recoveries SET next_attempt_at=clock_timestamp()+interval '1 minute' WHERE id=item AND platform_entity_id=entity AND environment='SANDBOX' AND state='APPROVED';
 UPDATE public.reconciliation_cases SET next_attempt_at=clock_timestamp()+interval '1 minute' WHERE id=item AND platform_entity_id=entity AND environment='SANDBOX' AND state='REPAIR_REQUESTED';
 UPDATE public.reconciliation_cases SET next_attempt_at=clock_timestamp()+interval '1 minute' WHERE id=item AND platform_entity_id=entity AND environment='SANDBOX' AND state='REVIEWED';
 UPDATE public.settlement_reports SET next_attempt_at=clock_timestamp()+interval '1 minute' WHERE id=item AND platform_entity_id=entity AND environment='SANDBOX' AND state='APPROVED';
 PERFORM public.treasury_audit(item,'TREASURY_RETRY_DEFERRED'); RETURN item;
END $$;
ALTER TABLE settlement_import_requests ENABLE ROW LEVEL SECURITY;
ALTER TABLE settlement_import_requests FORCE ROW LEVEL SECURITY;
CREATE POLICY import_read ON settlement_import_requests FOR SELECT USING(platform_allowed(platform_entity_id,environment,'platform:reconciliation:read'));
REVOKE ALL ON settlement_import_requests FROM PUBLIC,app_user,app_worker;
GRANT SELECT ON settlement_import_requests TO app_user;
REVOKE ALL ON FUNCTION settlement_request_import(uuid,bigint,bigint,uuid),treasury_next(uuid,uuid),treasury_import_complete(uuid),treasury_defer(uuid) FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION settlement_request_import(uuid,bigint,bigint,uuid),treasury_import_complete(uuid),treasury_defer(uuid) TO app_user;
GRANT EXECUTE ON FUNCTION treasury_next(uuid,uuid) TO app_worker;
