CREATE TABLE settlement_reports (
 id uuid PRIMARY KEY, platform_entity_id uuid NOT NULL REFERENCES platform_entities(id), environment text NOT NULL CHECK(environment='SANDBOX'),
 provider_account_id uuid NOT NULL REFERENCES provider_accounts(id), period_from bigint NOT NULL, period_until bigint NOT NULL CHECK(period_until>period_from),
 provenance text NOT NULL CHECK(provenance='MOCK_PSP_AUTHENTICATED_API_V1'), expected_count integer NOT NULL CHECK(expected_count BETWEEN 0 AND 1000000),
 imported_count integer NOT NULL DEFAULT 0, state text NOT NULL DEFAULT 'IMPORTING' CHECK(state IN ('IMPORTING','REVIEW','APPROVED')),
 imported_by uuid NOT NULL, approved_by uuid REFERENCES users(id), approver_auth_version bigint,
 created_at timestamptz NOT NULL DEFAULT clock_timestamp(), CHECK(imported_count<=expected_count)
);
CREATE TABLE settlement_lines (
 report_id uuid NOT NULL REFERENCES settlement_reports(id), line_no integer NOT NULL CHECK(line_no>=0),
 operation_id uuid NOT NULL, kind text NOT NULL CHECK(kind IN ('SALE','REFUND','PAYOUT','TRANSFER','DISPUTE')),
 remote_reference varchar(255) NOT NULL, outcome text NOT NULL, amount numeric(19,4) NOT NULL CHECK(amount>0),
 currency varchar(3) NOT NULL REFERENCES ledger_currencies(currency), fee numeric(19,4) NOT NULL CHECK(fee>=0 AND fee<=amount),
 net numeric(19,4) NOT NULL CHECK(net=amount-fee), occurred_at bigint NOT NULL, fingerprint text NOT NULL,
 funding_event_id uuid REFERENCES outbox_events(id), funding_journal_id uuid REFERENCES ledger_journals(id),
 PRIMARY KEY(report_id,line_no)
);
CREATE INDEX settlement_operation ON settlement_lines(report_id,operation_id);
CREATE TABLE reconciliation_cases (
 id uuid PRIMARY KEY, report_id uuid NOT NULL REFERENCES settlement_reports(id), organization_id uuid REFERENCES organizations(id),
 platform_entity_id uuid NOT NULL REFERENCES platform_entities(id), environment text NOT NULL CHECK(environment='SANDBOX'),
 category text NOT NULL CHECK(category IN ('OPERATIONAL','SETTLEMENT')), code text NOT NULL,
 severity text NOT NULL CHECK(severity IN ('WARNING','CRITICAL')), local_id uuid, remote_operation_id uuid,
 state text NOT NULL DEFAULT 'OPEN' CHECK(state IN ('OPEN','REVIEWED','REPAIR_REQUESTED','RESOLVED')),
 owner_id uuid REFERENCES users(id), reason varchar(500), version bigint NOT NULL DEFAULT 0,
 created_at timestamptz NOT NULL DEFAULT clock_timestamp(), UNIQUE NULLS NOT DISTINCT(report_id,category,code,local_id,remote_operation_id)
);
CREATE TABLE settlement_batches (
 report_id uuid NOT NULL REFERENCES settlement_reports(id), currency varchar(3) NOT NULL,
 sale_count integer NOT NULL, gross numeric NOT NULL, fees numeric NOT NULL, net numeric NOT NULL,
 refunds numeric NOT NULL, payouts numeric NOT NULL, transfers numeric NOT NULL,
 PRIMARY KEY(report_id,currency), CHECK(gross-fees=net)
);
CREATE VIEW treasury_local_operations AS
 SELECT a.provider_operation_id AS operation_id,p.id AS local_id,p.organization_id,p.platform_entity_id,p.environment,p.provider_account_id,
 'SALE'::text AS kind,p.amount,p.currency,a.provider_reference,a.state,p.created_at,
 EXISTS(SELECT 1 FROM ledger_journals j WHERE j.payment_id=p.payment_id AND j.effect='CAPTURE') AS posted,p.payment_id AS source_payment_id
 FROM payment_operations p JOIN provider_attempts a ON a.operation_id=p.id
 UNION ALL
 SELECT a.provider_operation_id,p.id,p.organization_id,p.platform_entity_id,p.environment,p.provider_account_id,'REFUND',p.amount,p.currency,a.provider_reference,a.state,p.created_at,
 EXISTS(SELECT 1 FROM ledger_reservations r WHERE r.id=p.approval_id AND r.state='CONSUMED'),p.payment_id
 FROM refund_operations p JOIN refund_provider_attempts a ON a.operation_id=p.id
 UNION ALL SELECT p.id,p.id,p.organization_id,p.platform_entity_id,p.environment,p.provider_account_id,'PAYOUT',p.amount,p.currency,p.provider_reference,p.state,p.created_at,p.posted,NULL::uuid FROM payout_requests p;
REVOKE ALL ON treasury_local_operations FROM PUBLIC,app_user,app_worker;

CREATE FUNCTION settlement_begin(report uuid, account uuid, period_start bigint, period_end bigint, total integer) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_service(); existing public.settlement_reports;
BEGIN
 PERFORM public.provider_execute_authorize(account,'REPORT');
 IF period_start IS NULL OR period_start<0 OR period_end IS NULL OR period_end<=period_start OR period_end>extract(epoch FROM clock_timestamp())*1000
 OR total IS NULL OR total NOT BETWEEN 0 AND 1000000 THEN RAISE EXCEPTION 'Invalid settlement period/count' USING ERRCODE='22023'; END IF;
 INSERT INTO public.settlement_reports(id,platform_entity_id,environment,provider_account_id,period_from,period_until,provenance,expected_count,imported_by)
 VALUES(report,entity,'SANDBOX',account,period_start,period_end,'MOCK_PSP_AUTHENTICATED_API_V1',total,NULLIF(current_setting('app.actor_id',true),'')::uuid) ON CONFLICT DO NOTHING;
 SELECT * INTO STRICT existing FROM public.settlement_reports WHERE id=report FOR SHARE;
 IF (existing.platform_entity_id,existing.provider_account_id,existing.period_from,existing.period_until,existing.expected_count)
 IS DISTINCT FROM (entity,account,period_start,period_end,total) THEN RAISE EXCEPTION 'Report scope conflict' USING ERRCODE='23505'; END IF;
 RETURN report;
END $$;
CREATE FUNCTION settlement_page(report uuid, page_offset integer, page jsonb) RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_service(); r public.settlement_reports; item jsonb; line_position integer:=page_offset;
 amount numeric; fee numeric; net numeric; hash text; existing public.settlement_lines; digits integer;
BEGIN
 SELECT * INTO r FROM public.settlement_reports WHERE id=report AND platform_entity_id=entity AND environment='SANDBOX' FOR UPDATE;
 IF NOT FOUND THEN RAISE EXCEPTION 'Report outside scope' USING ERRCODE='42501'; END IF;
 IF page_offset IS NULL OR page_offset<0 OR page_offset>r.imported_count OR jsonb_typeof(page) IS DISTINCT FROM 'array' OR jsonb_array_length(page)>200
 OR page_offset+jsonb_array_length(page)>r.expected_count THEN RAISE EXCEPTION 'Invalid report page' USING ERRCODE='22023'; END IF;
 FOR item IN SELECT value FROM jsonb_array_elements(page) LOOP
 hash:=encode(sha256(convert_to(item::text,'UTF8')),'hex');
 SELECT * INTO existing FROM public.settlement_lines WHERE report_id=report AND line_no=line_position;
 IF FOUND THEN IF existing.fingerprint<>hash THEN RAISE EXCEPTION 'Report line conflict' USING ERRCODE='23505'; END IF;
 ELSE
 IF r.state<>'IMPORTING' THEN RAISE EXCEPTION 'Report sealed' USING ERRCODE='23514'; END IF;
 amount:=(item->>'amount')::numeric; fee:=(item->>'fee')::numeric; net:=(item->>'net')::numeric;
 SELECT minor_units INTO digits FROM public.ledger_currencies WHERE currency=item->>'currency';
 IF digits IS NULL OR amount<>round(amount,digits) OR fee<>round(fee,digits) OR net<>round(net,digits)
 OR (item->>'occurredAt')::bigint<r.period_from OR (item->>'occurredAt')::bigint>=r.period_until
 THEN RAISE EXCEPTION 'Invalid settlement money/period' USING ERRCODE='22023'; END IF;
 INSERT INTO public.settlement_lines(report_id,line_no,operation_id,kind,remote_reference,outcome,amount,currency,fee,net,occurred_at,fingerprint)
 VALUES(report,line_position,(item->>'operationId')::uuid,item->>'kind',item->>'reference',item->>'outcome',amount,item->>'currency',fee,net,(item->>'occurredAt')::bigint,hash);
 END IF; line_position:=line_position+1; END LOOP;
 UPDATE public.settlement_reports SET imported_count=GREATEST(imported_count,line_position) WHERE id=report; RETURN line_position;
END $$;
CREATE FUNCTION settlement_finish(report uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_service(); r public.settlement_reports;
BEGIN
 SELECT * INTO r FROM public.settlement_reports WHERE id=report AND platform_entity_id=entity AND environment='SANDBOX' FOR UPDATE;
 IF NOT FOUND OR r.imported_count<>r.expected_count THEN RAISE EXCEPTION 'Complete scoped report required' USING ERRCODE='23514'; END IF;
 IF r.state<>'IMPORTING' THEN RETURN r.id; END IF;
 INSERT INTO public.reconciliation_cases(id,report_id,organization_id,platform_entity_id,environment,category,code,severity,local_id,remote_operation_id)
 SELECT gen_random_uuid(),r.id,l.organization_id,entity,'SANDBOX','OPERATIONAL',
 CASE WHEN l.operation_id IS NULL THEN CASE WHEN s.kind='REFUND' THEN 'UNEXPECTED_REFUND' WHEN s.kind='DISPUTE' THEN 'UNEXPECTED_DISPUTE' ELSE 'MISSING_LOCAL' END
 WHEN (l.amount,l.currency,l.kind) IS DISTINCT FROM (s.amount,s.currency,s.kind) THEN 'AMOUNT_CURRENCY_KIND_MISMATCH'
 WHEN l.provider_reference IS NOT NULL AND l.provider_reference<>s.remote_reference THEN 'REFERENCE_MISMATCH'
 WHEN s.outcome='CONFIRMED_SUCCESS' AND l.state<>'SUCCEEDED' THEN 'STATUS_MISMATCH'
 WHEN s.outcome='CONFIRMED_SUCCESS' AND NOT l.posted THEN 'UNPOSTED_SUCCESS'
 WHEN s.outcome='FINAL_DECLINE' AND l.state NOT IN ('FAILED','DECLINED','REJECTED') THEN 'STATUS_MISMATCH'
 ELSE 'UNKNOWN' END,'CRITICAL',l.local_id,s.operation_id
 FROM public.settlement_lines s LEFT JOIN public.treasury_local_operations l ON l.operation_id=s.operation_id AND l.provider_account_id=r.provider_account_id AND l.environment='SANDBOX' AND l.platform_entity_id=entity
 WHERE s.report_id=r.id AND (l.operation_id IS NULL OR (l.amount,l.currency,l.kind) IS DISTINCT FROM (s.amount,s.currency,s.kind)
 OR (l.provider_reference IS NOT NULL AND l.provider_reference<>s.remote_reference)
 OR (s.outcome='CONFIRMED_SUCCESS' AND (l.state<>'SUCCEEDED' OR NOT l.posted))
 OR (s.outcome='FINAL_DECLINE' AND l.state NOT IN ('FAILED','DECLINED','REJECTED')) OR s.outcome NOT IN ('CONFIRMED_SUCCESS','FINAL_DECLINE')) ON CONFLICT DO NOTHING;
 INSERT INTO public.reconciliation_cases(id,report_id,platform_entity_id,environment,category,code,severity,remote_operation_id)
 SELECT gen_random_uuid(),r.id,entity,'SANDBOX','SETTLEMENT','DUPLICATE_REMOTE','CRITICAL',operation_id FROM public.settlement_lines WHERE report_id=r.id GROUP BY operation_id HAVING count(*)>1 ON CONFLICT DO NOTHING;
 INSERT INTO public.reconciliation_cases(id,report_id,organization_id,platform_entity_id,environment,category,code,severity,local_id,remote_operation_id)
 SELECT gen_random_uuid(),r.id,l.organization_id,entity,'SANDBOX','OPERATIONAL','MISSING_REMOTE','WARNING',l.local_id,l.operation_id FROM public.treasury_local_operations l
 WHERE l.provider_account_id=r.provider_account_id AND l.platform_entity_id=entity AND l.environment='SANDBOX'
 AND extract(epoch FROM l.created_at)*1000>=r.period_from AND extract(epoch FROM l.created_at)*1000<r.period_until
 AND l.state NOT IN ('READY','REQUESTED','CANCELLED') AND NOT EXISTS(SELECT 1 FROM public.settlement_lines s WHERE s.report_id=r.id AND s.operation_id=l.operation_id) ON CONFLICT DO NOTHING;
 INSERT INTO public.settlement_batches(report_id,currency,sale_count,gross,fees,net,refunds,payouts,transfers)
 SELECT r.id,currency,count(*) FILTER(WHERE kind='SALE'),COALESCE(sum(amount) FILTER(WHERE kind='SALE'),0),COALESCE(sum(fee) FILTER(WHERE kind='SALE'),0),
 COALESCE(sum(net) FILTER(WHERE kind='SALE'),0),COALESCE(sum(amount) FILTER(WHERE kind='REFUND'),0),COALESCE(sum(amount) FILTER(WHERE kind='PAYOUT'),0),COALESCE(sum(amount) FILTER(WHERE kind='TRANSFER'),0)
 FROM public.settlement_lines WHERE report_id=r.id AND outcome='CONFIRMED_SUCCESS' GROUP BY currency;
 INSERT INTO public.reconciliation_cases(id,report_id,organization_id,platform_entity_id,environment,category,code,severity,local_id,remote_operation_id)
 SELECT gen_random_uuid(),r.id,l.organization_id,entity,'SANDBOX','SETTLEMENT','FUNDING_MISSING','WARNING',l.local_id,l.operation_id
 FROM public.settlement_lines s JOIN public.treasury_local_operations l ON l.operation_id=s.operation_id AND l.kind='SALE' AND l.provider_account_id=r.provider_account_id AND l.platform_entity_id=entity AND l.environment='SANDBOX'
 WHERE s.report_id=r.id AND s.kind='SALE' AND s.outcome='CONFIRMED_SUCCESS' AND l.posted AND (s.amount,s.currency)=(l.amount,l.currency)
 AND NOT EXISTS(SELECT 1 FROM public.ledger_journals j WHERE j.payment_id=l.source_payment_id AND j.effect='FUNDING') ON CONFLICT DO NOTHING;
 INSERT INTO public.reconciliation_cases(id,report_id,organization_id,platform_entity_id,environment,category,code,severity,local_id,remote_operation_id)
 SELECT gen_random_uuid(),r.id,l.organization_id,entity,'SANDBOX','SETTLEMENT','FEE_NET_MISMATCH','CRITICAL',l.local_id,l.operation_id
 FROM public.settlement_lines s JOIN public.treasury_local_operations l ON l.operation_id=s.operation_id AND l.kind='SALE' AND l.provider_account_id=r.provider_account_id AND l.platform_entity_id=entity AND l.environment='SANDBOX'
 JOIN public.ledger_journals j ON j.payment_id=l.source_payment_id AND j.effect='FUNDING'
 WHERE s.report_id=r.id AND (j.provider_fee<>s.fee OR j.gross-j.provider_fee<>s.net) ON CONFLICT DO NOTHING;
 UPDATE public.settlement_reports SET state='REVIEW' WHERE id=r.id;
 PERFORM public.treasury_audit(r.id,'SETTLEMENT_IMPORTED'); RETURN r.id;
END $$;
CREATE FUNCTION settlement_approve(report uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_finance(); r public.settlement_reports;
BEGIN
 SELECT * INTO r FROM public.settlement_reports WHERE id=report AND platform_entity_id=entity AND environment='SANDBOX' FOR UPDATE;
 IF NOT FOUND OR r.state='IMPORTING' OR EXISTS(SELECT 1 FROM public.reconciliation_cases WHERE report_id=r.id AND severity='CRITICAL' AND state<>'RESOLVED')
 THEN RAISE EXCEPTION 'Unresolved critical report exceptions' USING ERRCODE='23514'; END IF;
 IF r.state='APPROVED' THEN RETURN r.id; END IF;
 UPDATE public.settlement_reports SET state='APPROVED',approved_by=public.execution_user(),approver_auth_version=(SELECT auth_version FROM public.users WHERE id=public.execution_user()) WHERE id=r.id;
 PERFORM public.treasury_audit(r.id,'SETTLEMENT_APPROVED'); RETURN r.id;
END $$;
CREATE FUNCTION reconciliation_review(exception uuid, expected_version bigint, reason_text text, repair boolean) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_finance(); c public.reconciliation_cases;
BEGIN
 SELECT * INTO c FROM public.reconciliation_cases WHERE id=exception AND platform_entity_id=entity AND environment='SANDBOX' FOR UPDATE;
 IF NOT FOUND OR c.version IS DISTINCT FROM expected_version THEN RAISE EXCEPTION 'Stale exception review' USING ERRCODE='23505'; END IF;
 IF reason_text IS NULL OR length(btrim(reason_text)) NOT BETWEEN 3 AND 500 OR c.state='RESOLVED' THEN RAISE EXCEPTION 'Review reason required' USING ERRCODE='22023'; END IF;
 IF repair AND c.code NOT IN ('STATUS_MISMATCH','UNPOSTED_SUCCESS','MISSING_REMOTE','UNKNOWN','FUNDING_MISSING') THEN RAISE EXCEPTION 'No automatic repair for this exception' USING ERRCODE='23514'; END IF;
 UPDATE public.reconciliation_cases SET state=CASE WHEN repair THEN 'REPAIR_REQUESTED' ELSE 'REVIEWED' END,owner_id=public.execution_user(),reason=reason_text,version=version+1 WHERE id=c.id;
 PERFORM public.treasury_audit(c.id,'RECONCILIATION_REVIEWED'); RETURN c.id;
END $$;
CREATE FUNCTION reconciliation_repair(exception uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_service(); c public.reconciliation_cases; changed integer;
BEGIN
 SELECT * INTO c FROM public.reconciliation_cases WHERE id=exception AND platform_entity_id=entity AND environment='SANDBOX' FOR UPDATE;
 IF NOT FOUND OR c.state<>'REPAIR_REQUESTED' OR c.code NOT IN ('STATUS_MISMATCH','UNPOSTED_SUCCESS','MISSING_REMOTE','UNKNOWN')
 THEN RAISE EXCEPTION 'Approved operational query/accounting repair required' USING ERRCODE='42501'; END IF;
 -- Existing worker remains the only writer of payment/refund outcome and accounting state.
 UPDATE public.worker_tasks SET next_attempt_at=clock_timestamp() WHERE aggregate_id=c.local_id AND platform_entity_id=entity AND environment='SANDBOX'
 AND task_type IN ('PAYMENT_EXECUTE','REFUND_EXECUTE') AND status='PENDING';
 GET DIAGNOSTICS changed=ROW_COUNT;
 IF changed=0 THEN RAISE EXCEPTION 'No recoverable idle task; review required' USING ERRCODE='23514'; END IF;
 UPDATE public.reconciliation_cases SET state='REVIEWED',version=version+1 WHERE id=c.id;
 PERFORM public.treasury_audit(c.id,'RECONCILIATION_QUERY_REQUESTED'); RETURN c.id;
END $$;
CREATE FUNCTION settlement_fund(report uuid, line_position integer) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_service(); r public.settlement_reports; s public.settlement_lines; l record; evidence uuid; journal uuid;
BEGIN
 SELECT * INTO r FROM public.settlement_reports WHERE id=report AND platform_entity_id=entity AND environment='SANDBOX' FOR SHARE;
 IF NOT FOUND OR r.state<>'APPROVED' OR NOT EXISTS(SELECT 1 FROM public.users u JOIN public.platform_user_roles pr ON pr.user_id=u.id AND pr.role='PLATFORM_FINANCE'
 WHERE u.id=r.approved_by AND u.status='ACTIVE' AND u.email_verified_at IS NOT NULL AND u.auth_version=r.approver_auth_version)
 THEN RAISE EXCEPTION 'Current finance settlement approval required' USING ERRCODE='42501'; END IF;
 SELECT * INTO s FROM public.settlement_lines WHERE report_id=r.id AND line_no=line_position FOR UPDATE;
 IF NOT FOUND OR s.kind<>'SALE' OR s.outcome<>'CONFIRMED_SUCCESS' THEN RAISE EXCEPTION 'Confirmed settlement sale required' USING ERRCODE='23514'; END IF;
 IF s.funding_journal_id IS NOT NULL THEN RETURN s.funding_journal_id; END IF;
 SELECT * INTO l FROM public.treasury_local_operations WHERE operation_id=s.operation_id AND provider_account_id=r.provider_account_id AND platform_entity_id=entity AND environment='SANDBOX';
 IF NOT FOUND OR NOT l.posted OR (l.amount,l.currency,l.provider_reference) IS DISTINCT FROM (s.amount,s.currency,s.remote_reference)
 OR EXISTS(SELECT 1 FROM public.settlement_lines WHERE report_id=r.id AND operation_id=s.operation_id GROUP BY operation_id HAVING count(*)>1)
 THEN RAISE EXCEPTION 'Matched posted capture required' USING ERRCODE='23514'; END IF;
 evidence:=gen_random_uuid();
 INSERT INTO public.outbox_events(id,scope_kind,scope_id,organization_id,environment,event_type,schema_version,aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,payload)
 VALUES(evidence,'ORGANIZATION',l.organization_id,l.organization_id,'SANDBOX','PAYMENT_FUNDING_CONFIRMED',1,'PAYMENT',l.source_payment_id,1,'SERVICE',
 NULLIF(current_setting('app.actor_id',true),'')::uuid,current_setting('app.correlation_id',true),jsonb_build_object('reportId',r.id,'line',line_position,'providerReference',s.remote_reference));
 journal:=public.ledger_post_funding(evidence,s.currency,s.fee);
 UPDATE public.settlement_lines SET funding_event_id=evidence,funding_journal_id=journal WHERE report_id=r.id AND line_no=line_position;
 UPDATE public.reconciliation_cases SET state='RESOLVED',version=version+1 WHERE report_id=r.id AND code='FUNDING_MISSING' AND remote_operation_id=s.operation_id;
 PERFORM public.treasury_audit(r.id,'SETTLEMENT_FUNDED'); RETURN journal;
END $$;

CREATE TRIGGER settlement_batch_immutable BEFORE UPDATE OR DELETE ON settlement_batches FOR EACH ROW EXECUTE FUNCTION ledger_immutable();
ALTER TABLE settlement_reports ENABLE ROW LEVEL SECURITY;
ALTER TABLE settlement_reports FORCE ROW LEVEL SECURITY;
CREATE POLICY report_read ON settlement_reports FOR SELECT USING(platform_allowed(platform_entity_id,environment,'platform:reconciliation:read'));
ALTER TABLE reconciliation_cases ENABLE ROW LEVEL SECURITY;
ALTER TABLE reconciliation_cases FORCE ROW LEVEL SECURITY;
CREATE POLICY case_read ON reconciliation_cases FOR SELECT USING(platform_allowed(platform_entity_id,environment,'platform:reconciliation:read') OR tenant_allowed(organization_id,environment,'org:reconciliation:read'));
ALTER TABLE settlement_lines ENABLE ROW LEVEL SECURITY;
ALTER TABLE settlement_lines FORCE ROW LEVEL SECURITY;
CREATE POLICY line_read ON settlement_lines FOR SELECT USING(EXISTS(SELECT 1 FROM settlement_reports r WHERE r.id=report_id AND platform_allowed(r.platform_entity_id,r.environment,'platform:reconciliation:read')));
ALTER TABLE settlement_batches ENABLE ROW LEVEL SECURITY;
ALTER TABLE settlement_batches FORCE ROW LEVEL SECURITY;
CREATE POLICY batch_read ON settlement_batches FOR SELECT USING(EXISTS(SELECT 1 FROM settlement_reports r WHERE r.id=report_id AND platform_allowed(r.platform_entity_id,r.environment,'platform:reconciliation:read')));
REVOKE ALL ON settlement_reports,settlement_lines,settlement_batches,reconciliation_cases FROM PUBLIC,app_user,app_worker;
GRANT SELECT ON settlement_reports,settlement_lines,settlement_batches,reconciliation_cases TO app_user;
REVOKE ALL ON FUNCTION settlement_begin(uuid,uuid,bigint,bigint,integer),settlement_page(uuid,integer,jsonb),settlement_finish(uuid),settlement_approve(uuid),
 reconciliation_review(uuid,bigint,text,boolean),reconciliation_repair(uuid),settlement_fund(uuid,integer) FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION settlement_begin(uuid,uuid,bigint,bigint,integer),settlement_page(uuid,integer,jsonb),settlement_finish(uuid),settlement_approve(uuid),
 reconciliation_review(uuid,bigint,text,boolean),reconciliation_repair(uuid),settlement_fund(uuid,integer) TO app_user;
