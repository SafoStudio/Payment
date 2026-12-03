-- A user request is never a provider confirmation. Runtime financial evidence is append-only.
ALTER TABLE outbox_events ADD CHECK(event_type NOT IN (
  'PAYMENT_CAPTURE_CONFIRMED','PAYMENT_FUNDING_CONFIRMED',
  'RESERVATION_UNKNOWN','RESERVATION_FAILED','RESERVATION_SUCCEEDED') OR actor_kind='SERVICE');
CREATE FUNCTION immutable_financial_evidence() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF OLD.event_type IN ('PAYMENT_CAPTURE_CONFIRMED','PAYMENT_FUNDING_CONFIRMED',
    'RESERVATION_UNKNOWN','RESERVATION_FAILED','RESERVATION_SUCCEEDED')
    THEN RAISE EXCEPTION 'Immutable financial evidence' USING ERRCODE='23514'; END IF;
  IF TG_OP='DELETE' THEN RETURN OLD; END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER financial_evidence_immutable BEFORE UPDATE OR DELETE ON outbox_events
  FOR EACH ROW EXECUTE FUNCTION immutable_financial_evidence();
REVOKE ALL ON FUNCTION immutable_financial_evidence() FROM PUBLIC,app_user,app_worker;

CREATE VIEW merchant_statement WITH (security_barrier=true) AS
SELECT j.id AS journal_id,e.line_no,e.organization_id,e.environment,e.currency,
  a.account_kind,e.side,e.amount,j.effect,j.business_reference,j.created_at
FROM ledger_entries e JOIN ledger_accounts a ON a.id=e.account_id JOIN ledger_journals j ON j.id=e.journal_id
WHERE e.organization_id IS NOT NULL AND a.organization_id=e.organization_id
  AND tenant_allowed(e.organization_id,e.environment,'org:ledger:read');
GRANT SELECT ON merchant_statement TO app_user;
