CREATE TABLE revoked_webauthn_credentials (
  credential_hash varchar(64) PRIMARY KEY CHECK(credential_hash ~ '^[0-9a-f]{64}$'),
  revoked_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
REVOKE ALL ON TABLE revoked_webauthn_credentials FROM PUBLIC,app_user,app_worker;

CREATE FUNCTION remember_webauthn_revocation() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
  INSERT INTO public.revoked_webauthn_credentials(credential_hash)
    VALUES(encode(sha256(convert_to(OLD.credential_id,'UTF8')),'hex'))
    ON CONFLICT DO NOTHING;
  RETURN NULL;
END $$;

-- A WebAuthn assertion already in progress can try to insert after its update finds
-- the credential deleted. Check after the insert has waited for that deletion.
CREATE FUNCTION reject_revoked_webauthn_credential() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
  IF EXISTS(SELECT 1 FROM public.revoked_webauthn_credentials r
    WHERE r.credential_hash=encode(sha256(convert_to(NEW.credential_id,'UTF8')),'hex')) THEN
    RAISE EXCEPTION 'Passkey has been revoked' USING ERRCODE='23514';
  END IF;
  RETURN NULL;
END $$;

CREATE TRIGGER remember_webauthn_revocation AFTER DELETE ON user_credentials
  FOR EACH ROW EXECUTE FUNCTION remember_webauthn_revocation();
CREATE TRIGGER reject_revoked_webauthn_credential AFTER INSERT ON user_credentials
  FOR EACH ROW EXECUTE FUNCTION reject_revoked_webauthn_credential();
REVOKE ALL ON FUNCTION remember_webauthn_revocation(),reject_revoked_webauthn_credential()
  FROM PUBLIC,app_user,app_worker;
