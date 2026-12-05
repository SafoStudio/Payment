CREATE FUNCTION treasury_position(report uuid) RETURNS TABLE(currency text,report_cash numeric,source_available numeric,source_pending numeric,
 source_held numeric,book_assets numeric,merchant_liabilities numeric,merchant_receivables numeric,fee_income numeric,balance_gap numeric)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE r public.settlement_reports; b public.books; assets numeric; liabilities numeric; receivables numeric; fees numeric; remote_cash numeric;
BEGIN
 SELECT * INTO r FROM public.settlement_reports WHERE id=report;
 IF NOT FOUND OR public.platform_allowed(r.platform_entity_id,r.environment,'platform:reconciliation:read') IS NOT TRUE
 THEN RAISE EXCEPTION 'Scoped reconciliation reader required' USING ERRCODE='42501'; END IF;
 FOR b IN SELECT * FROM public.books WHERE platform_entity_id=r.platform_entity_id AND environment=r.environment LOOP
 SELECT COALESCE(sum(CASE WHEN a.account_kind IN ('PSP_AVAILABLE','PSP_PENDING') THEN CASE e.side WHEN 'DEBIT' THEN e.amount ELSE -e.amount END ELSE 0 END),0),
 COALESCE(sum(CASE WHEN a.account_kind LIKE 'MERCHANT_%' AND a.account_kind<>'MERCHANT_RECEIVABLE' THEN CASE e.side WHEN 'CREDIT' THEN e.amount ELSE -e.amount END ELSE 0 END),0),
 COALESCE(sum(CASE WHEN a.account_kind='MERCHANT_RECEIVABLE' THEN CASE e.side WHEN 'DEBIT' THEN e.amount ELSE -e.amount END ELSE 0 END),0),
 COALESCE(sum(CASE WHEN a.account_kind='FEE_INCOME' THEN CASE e.side WHEN 'CREDIT' THEN e.amount ELSE -e.amount END ELSE 0 END),0)
 INTO assets,liabilities,receivables,fees FROM public.ledger_accounts a JOIN public.ledger_entries e ON e.account_id=a.id WHERE a.book_id=b.id;
 SELECT CASE WHEN r.period_from=0 THEN COALESCE(sum(CASE WHEN s.kind='SALE' THEN s.net WHEN s.kind IN ('REFUND','PAYOUT','TRANSFER','DISPUTE') THEN -s.amount ELSE 0 END),0) END
 INTO remote_cash FROM public.settlement_lines s WHERE s.report_id=r.id AND s.currency=b.currency AND s.outcome='CONFIRMED_SUCCESS';
 RETURN QUERY SELECT b.currency::text,remote_cash,public.ledger_balance(b.id,'PSP_AVAILABLE',NULL,r.provider_account_id),public.ledger_balance(b.id,'PSP_PENDING',NULL,r.provider_account_id),
 (SELECT COALESCE(sum(lr.amount),0) FROM public.ledger_reservations lr WHERE lr.book_id=b.id AND lr.provider_account_id=r.provider_account_id AND lr.state IN ('OPEN','UNKNOWN')),
 assets,liabilities,receivables,fees,assets+receivables-liabilities-fees;
 END LOOP;
END $$;

CREATE FUNCTION reconciliation_refresh(exception uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=public.treasury_service(); c public.reconciliation_cases; r public.settlement_reports; s public.settlement_lines; l record;
BEGIN
 SELECT * INTO c FROM public.reconciliation_cases WHERE id=exception AND platform_entity_id=entity AND environment='SANDBOX' FOR UPDATE;
 IF NOT FOUND OR c.code NOT IN ('STATUS_MISMATCH','UNPOSTED_SUCCESS','UNKNOWN','FUNDING_MISSING')
 THEN RAISE EXCEPTION 'Exception requires independent investigation' USING ERRCODE='23514'; END IF;
 SELECT * INTO STRICT r FROM public.settlement_reports WHERE id=c.report_id;
 SELECT * INTO s FROM public.settlement_lines WHERE report_id=r.id AND operation_id=c.remote_operation_id;
 SELECT * INTO l FROM public.treasury_local_operations WHERE local_id=c.local_id AND operation_id=c.remote_operation_id AND platform_entity_id=entity AND environment='SANDBOX' AND provider_account_id=r.provider_account_id;
 IF NOT FOUND OR s.operation_id IS NULL OR (l.amount,l.currency,l.provider_reference) IS DISTINCT FROM (s.amount,s.currency,s.remote_reference)
 OR NOT ((s.outcome='CONFIRMED_SUCCESS' AND l.state='SUCCEEDED' AND l.posted) OR (s.outcome='FINAL_DECLINE' AND l.state IN ('FAILED','DECLINED','REJECTED')))
 OR (c.code='FUNDING_MISSING' AND NOT EXISTS(SELECT 1 FROM public.ledger_journals WHERE payment_id=l.source_payment_id AND effect='FUNDING'))
 THEN RAISE EXCEPTION 'Discrepancy is still present' USING ERRCODE='23514'; END IF;
 UPDATE public.reconciliation_cases SET state='RESOLVED',version=version+1 WHERE id=c.id AND state<>'RESOLVED';
 PERFORM public.treasury_audit(c.id,'RECONCILIATION_RESOLVED'); RETURN c.id;
END $$;
REVOKE ALL ON FUNCTION treasury_position(uuid),reconciliation_refresh(uuid) FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION treasury_position(uuid),reconciliation_refresh(uuid) TO app_user;
