-- Every approval prepared through the existing ledger API must still bind its payout intent.
CREATE FUNCTION payout_attach_approval() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
 UPDATE public.payout_requests SET approval_id=NEW.id WHERE evidence_id=NEW.evidence_event_id AND approval_id IS NULL;
 RETURN NEW;
END $$;
CREATE TRIGGER payout_attach_approval AFTER INSERT ON ledger_approvals FOR EACH ROW EXECUTE FUNCTION payout_attach_approval();
REVOKE ALL ON FUNCTION payout_attach_approval() FROM PUBLIC,app_user,app_worker;
