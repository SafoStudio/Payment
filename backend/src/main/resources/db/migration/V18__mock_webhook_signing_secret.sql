-- An intake service can decrypt only the exact mock account's signing key, not API credentials.
CREATE FUNCTION provider_mock_webhook_secret(account uuid,expected_adapter text)
RETURNS TABLE(ciphertext text,key_version integer,version bigint)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE g public.service_grants;r public.provider_accounts;c public.provider_credentials;
BEGIN
  g:=public.provider_inbox_authorize('platform:provider_event:ingest');
  SELECT * INTO r FROM public.provider_accounts WHERE id=account AND platform_entity_id=g.platform_entity_id
    AND environment=g.environment AND environment='SANDBOX' AND sandbox_only FOR SHARE;
  IF NOT FOUND OR expected_adapter IS NULL OR expected_adapter NOT IN ('atlas-card-mock','river-bank-mock','orbit-wallet-mock','summit-pay-mock')
    OR NOT EXISTS(SELECT 1 FROM public.providers p WHERE p.id=r.provider_id AND p.adapter_key=expected_adapter)
    THEN RAISE EXCEPTION 'Trusted mock webhook account required' USING ERRCODE='42501'; END IF;
  SELECT * INTO c FROM public.provider_credentials WHERE provider_account_id=r.id AND credential_key='webhook_secret'
    AND revoked_at IS NULL FOR SHARE;
  IF NOT FOUND THEN RAISE EXCEPTION 'Mock webhook key unavailable' USING ERRCODE='42501'; END IF;
  PERFORM public.provider_inbox_authorize('platform:provider_event:ingest');
  INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'PLATFORM',r.platform_entity_id,r.platform_entity_id,r.environment,r.id,
      'MOCK_WEBHOOK_SECRET_USED','SUCCESS','SERVICE',g.service_id,current_setting('app.correlation_id',true));
  RETURN QUERY SELECT c.ciphertext,c.key_version,c.version;
END $$;
REVOKE ALL ON FUNCTION provider_mock_webhook_secret(uuid,text) FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION provider_mock_webhook_secret(uuid,text) TO app_user;

-- Recheck the exact signing key inside the receipt commit, closing revocation/rotation races
-- between short decrypt, byte verification and persistence. No signing material is returned.
CREATE FUNCTION provider_mock_event_receive(account uuid,event_id text,event_type text,object_ref text,operation_key uuid,
  operation text,outcome text,result_ref text,error_code text,payload_hash text,expected_adapter text,signing_version bigint)
RETURNS uuid LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE key record;
BEGIN
  SELECT * INTO STRICT key FROM public.provider_mock_webhook_secret(account,expected_adapter);
  IF signing_version IS NULL OR key.version<>signing_version THEN
    RAISE EXCEPTION 'Mock signing authority changed' USING ERRCODE='42501'; END IF;
  RETURN public.provider_event_receive(account,event_id,event_type,object_ref,operation_key,operation,outcome,result_ref,error_code,payload_hash);
END $$;
REVOKE ALL ON FUNCTION provider_mock_event_receive(uuid,text,text,text,uuid,text,text,text,text,text,text,bigint) FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION provider_mock_event_receive(uuid,text,text,text,uuid,text,text,text,text,text,text,bigint) TO app_user;
