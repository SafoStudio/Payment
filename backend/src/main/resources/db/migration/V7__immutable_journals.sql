-- No processors or human money commands are enabled by this migration.
CREATE TABLE ledger_currencies (
  currency varchar(3) PRIMARY KEY CHECK(currency ~ '^[A-Z]{3}$'),
  minor_units smallint NOT NULL CHECK(minor_units BETWEEN 0 AND 4)
);
INSERT INTO ledger_currencies VALUES ('USD',2),('EUR',2),('GBP',2),('CHF',2),('JPY',0),('KWD',3),('CLF',4);
REVOKE ALL ON ledger_currencies FROM PUBLIC,app_user,app_worker;

ALTER TABLE ledger_accounts ALTER COLUMN code TYPE varchar(100);
ALTER TABLE ledger_accounts ADD COLUMN provider_account_id uuid;
ALTER TABLE ledger_accounts ADD FOREIGN KEY(platform_entity_id,environment,provider_account_id)
  REFERENCES provider_accounts(platform_entity_id,environment,id);
ALTER TABLE ledger_accounts ADD CHECK (
  (account_kind IN ('PSP_PENDING','PSP_AVAILABLE')) = (provider_account_id IS NOT NULL));

CREATE TABLE ledger_journals (
  id uuid PRIMARY KEY, platform_entity_id uuid NOT NULL, environment varchar(8) NOT NULL,
  currency varchar(3) NOT NULL REFERENCES ledger_currencies(currency), book_id uuid NOT NULL,
  organization_id uuid NOT NULL, payment_id uuid NOT NULL, merchant_provider_account_id uuid NOT NULL,
  provider_account_id uuid NOT NULL, effect varchar(16) NOT NULL CHECK(effect IN ('CAPTURE','FUNDING')),
  business_reference varchar(200) NOT NULL, fingerprint varchar(64) NOT NULL CHECK(fingerprint ~ '^[0-9a-f]{64}$'),
  evidence_scope varchar(16) NOT NULL DEFAULT 'ORGANIZATION' CHECK(evidence_scope='ORGANIZATION'),
  evidence_event_id uuid NOT NULL, gross numeric(19,4) NOT NULL CHECK(gross>0 AND gross<=999999999999999.9999),
  provider_fee numeric(19,4) NOT NULL CHECK(provider_fee>=0), platform_fee numeric(19,4) NOT NULL CHECK(platform_fee>=0),
  actor_id uuid NOT NULL, service_grant_id uuid NOT NULL, grant_version bigint NOT NULL DEFAULT 0 CHECK(grant_version>=0),
  correlation_id varchar(128) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT clock_timestamp(), creation_transaction xid8 NOT NULL DEFAULT pg_current_xact_id(),
  CHECK(provider_fee+platform_fee<=gross), CHECK(effect<>'CAPTURE' OR provider_fee+platform_fee=0),
  FOREIGN KEY(platform_entity_id,environment,currency,book_id)
    REFERENCES books(platform_entity_id,environment,currency,id),
  FOREIGN KEY(organization_id,environment,payment_id,merchant_provider_account_id,platform_entity_id,provider_account_id,currency)
    REFERENCES payments(organization_id,environment,id,merchant_provider_account_id,platform_entity_id,provider_account_id,currency),
  FOREIGN KEY(evidence_scope,organization_id,environment,evidence_event_id)
    REFERENCES outbox_events(scope_kind,scope_id,environment,id),
  UNIQUE(book_id,business_reference), UNIQUE(payment_id,effect),
  UNIQUE(platform_entity_id,environment,currency,book_id,id)
);
CREATE TABLE ledger_entries (
  journal_id uuid NOT NULL, line_no smallint NOT NULL CHECK(line_no BETWEEN 1 AND 100),
  platform_entity_id uuid NOT NULL, environment varchar(8) NOT NULL, currency varchar(3) NOT NULL,
  book_id uuid NOT NULL, account_id uuid NOT NULL, organization_id uuid,
  side varchar(6) NOT NULL CHECK(side IN ('DEBIT','CREDIT')),
  amount numeric(19,4) NOT NULL CHECK(amount>0 AND amount<=999999999999999.9999),
  PRIMARY KEY(journal_id,line_no),
  FOREIGN KEY(platform_entity_id,environment,currency,book_id,journal_id)
    REFERENCES ledger_journals(platform_entity_id,environment,currency,book_id,id),
  FOREIGN KEY(platform_entity_id,environment,currency,book_id,account_id)
    REFERENCES ledger_accounts(platform_entity_id,environment,currency,book_id,id)
);
CREATE INDEX ix_ledger_entry_account ON ledger_entries(account_id,journal_id);

CREATE FUNCTION ledger_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'Immutable ledger record' USING ERRCODE='23514'; END $$;
CREATE TRIGGER journal_immutable BEFORE UPDATE OR DELETE ON ledger_journals
  FOR EACH ROW EXECUTE FUNCTION ledger_immutable();
CREATE TRIGGER entry_immutable BEFORE UPDATE OR DELETE ON ledger_entries
  FOR EACH ROW EXECUTE FUNCTION ledger_immutable();
CREATE TRIGGER ledger_account_immutable BEFORE UPDATE OR DELETE ON ledger_accounts
  FOR EACH ROW EXECUTE FUNCTION ledger_immutable();

CREATE FUNCTION ledger_entry_dimensions() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE j public.ledger_journals; a public.ledger_accounts; digits integer;
BEGIN
  SELECT * INTO STRICT j FROM public.ledger_journals WHERE id=NEW.journal_id;
  SELECT * INTO STRICT a FROM public.ledger_accounts WHERE id=NEW.account_id;
  SELECT minor_units INTO STRICT digits FROM public.ledger_currencies WHERE currency=j.currency;
  IF j.creation_transaction<>pg_current_xact_id()
    OR (j.platform_entity_id,j.environment,j.currency,j.book_id) IS DISTINCT FROM
       (NEW.platform_entity_id,NEW.environment,NEW.currency,NEW.book_id)
    OR (a.platform_entity_id,a.environment,a.currency,a.book_id) IS DISTINCT FROM
       (j.platform_entity_id,j.environment,j.currency,j.book_id)
    OR NEW.organization_id IS DISTINCT FROM a.organization_id
    OR (a.organization_id IS NOT NULL AND a.organization_id<>j.organization_id)
    OR (a.provider_account_id IS NOT NULL AND a.provider_account_id<>j.provider_account_id)
    OR NEW.amount<>round(NEW.amount,digits)
    THEN RAISE EXCEPTION 'Invalid ledger entry partition or precision' USING ERRCODE='23514'; END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER entry_dimensions BEFORE INSERT ON ledger_entries
  FOR EACH ROW EXECUTE FUNCTION ledger_entry_dimensions();

CREATE FUNCTION ledger_balanced() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE target uuid; total numeric; line_count integer;
BEGIN
  IF TG_TABLE_NAME='ledger_journals' THEN target:=NEW.id; ELSE target:=NEW.journal_id; END IF;
  SELECT count(*),sum(CASE side WHEN 'DEBIT' THEN amount ELSE -amount END)
    INTO line_count,total FROM public.ledger_entries WHERE journal_id=target;
  IF line_count<2 OR total IS DISTINCT FROM 0::numeric
    THEN RAISE EXCEPTION 'Unbalanced ledger journal' USING ERRCODE='23514'; END IF;
  RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER journal_balanced AFTER INSERT ON ledger_journals
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger_balanced();
CREATE CONSTRAINT TRIGGER entries_balanced AFTER INSERT ON ledger_entries
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger_balanced();

CREATE FUNCTION ledger_source_immutable() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
  IF NEW.amount IS DISTINCT FROM OLD.amount AND EXISTS(
    SELECT 1 FROM public.ledger_journals WHERE payment_id=OLD.id)
    THEN RAISE EXCEPTION 'Posted payment amount is immutable' USING ERRCODE='23514'; END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER posted_payment_immutable BEFORE UPDATE OF amount ON payments
  FOR EACH ROW EXECUTE FUNCTION ledger_source_immutable();

-- Private helpers. Runtime cannot provision arbitrary accounts or insert arbitrary lines.
CREATE FUNCTION ledger_append_line(journal uuid, line integer, kind text, side text, value numeric) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE j public.ledger_journals; account uuid; org uuid; provider uuid; account_code text;
BEGIN
  IF value=0 THEN RETURN; END IF;
  SELECT * INTO STRICT j FROM public.ledger_journals WHERE id=journal;
  org:=CASE WHEN kind LIKE 'MERCHANT_%' THEN j.organization_id ELSE NULL END;
  provider:=CASE WHEN kind IN ('PSP_PENDING','PSP_AVAILABLE') THEN j.provider_account_id ELSE NULL END;
  account_code:='POST/'||kind||CASE WHEN provider IS NULL THEN '' ELSE '/'||provider::text END;
  INSERT INTO public.ledger_accounts(id,platform_entity_id,environment,currency,book_id,organization_id,code,account_kind,provider_account_id)
    VALUES(gen_random_uuid(),j.platform_entity_id,j.environment,j.currency,j.book_id,org,account_code,kind,provider)
    ON CONFLICT(book_id,organization_id,code) DO NOTHING;
  SELECT id INTO account FROM public.ledger_accounts a WHERE a.book_id=j.book_id
    AND a.organization_id IS NOT DISTINCT FROM org AND a.code=account_code AND a.account_kind=kind
    AND a.provider_account_id IS NOT DISTINCT FROM provider;
  IF account IS NULL THEN RAISE EXCEPTION 'Ledger account collision' USING ERRCODE='23514'; END IF;
  INSERT INTO public.ledger_entries(journal_id,line_no,platform_entity_id,environment,currency,book_id,account_id,organization_id,side,amount)
    VALUES(j.id,line::smallint,j.platform_entity_id,j.environment,j.currency,j.book_id,account,org,side,value);
END $$;

CREATE FUNCTION ledger_post_event(evidence uuid, expected_effect text, fee_currency text, psp_fee numeric, hub_fee numeric) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=NULLIF(current_setting('app.platform_entity_id',true),'')::uuid;
  env text:=current_setting('app.environment',true); e public.outbox_events; p public.payments;
  b public.books; previous public.ledger_journals; current_grant public.service_grants;
  target uuid; effect_ref text; content_hash text; digits integer;
BEGIN
  IF current_setting('app.actor_kind',true) IS DISTINCT FROM 'SERVICE'
    OR public.platform_allowed(entity,env,'platform:ledger:post') IS NOT TRUE
    THEN RAISE EXCEPTION 'Ledger posting denied' USING ERRCODE='42501'; END IF;
  SELECT * INTO e FROM public.outbox_events WHERE id=evidence;
  IF NOT FOUND OR e.scope_kind<>'ORGANIZATION' OR e.environment<>env OR e.aggregate_type<>'PAYMENT' OR e.schema_version<>1
    OR e.event_type IS DISTINCT FROM 'PAYMENT_'||expected_effect||'_CONFIRMED'
    OR expected_effect NOT IN ('CAPTURE','FUNDING')
    THEN RAISE EXCEPTION 'Invalid ledger evidence' USING ERRCODE='23514'; END IF;
  SELECT * INTO p FROM public.payments WHERE id=e.aggregate_id AND organization_id=e.organization_id
    AND environment=env AND platform_entity_id=entity;
  IF NOT FOUND THEN RAISE EXCEPTION 'Ledger source outside platform scope' USING ERRCODE='42501'; END IF;
  SELECT * INTO b FROM public.books WHERE platform_entity_id=entity AND environment=env AND currency=p.currency FOR UPDATE;
  IF NOT FOUND THEN RAISE EXCEPTION 'Ledger book unavailable' USING ERRCODE='23514'; END IF;
  -- Posting writers lock book before source; retain the current grant through commit.
  SELECT * INTO STRICT p FROM public.payments src WHERE src.id=p.id FOR SHARE;
  SELECT * INTO current_grant FROM public.service_grants g
    WHERE g.id=NULLIF(current_setting('app.service_grant_id',true),'')::uuid FOR SHARE;
  IF NOT FOUND OR current_grant.expires_at<=clock_timestamp()
    OR public.platform_allowed(entity,env,'platform:ledger:post') IS NOT TRUE
    THEN RAISE EXCEPTION 'Ledger grant changed while waiting' USING ERRCODE='42501'; END IF;
  SELECT minor_units INTO digits FROM public.ledger_currencies WHERE currency=p.currency;
  IF digits IS NULL OR p.amount<=0 OR p.amount>999999999999999.9999
    OR p.amount<>round(p.amount,digits) OR psp_fee IS NULL OR hub_fee IS NULL
    OR psp_fee<0 OR hub_fee<0 OR psp_fee+hub_fee>p.amount
    OR psp_fee<>round(psp_fee,digits) OR hub_fee<>round(hub_fee,digits)
    OR (expected_effect='CAPTURE' AND psp_fee+hub_fee<>0)
    OR (expected_effect='FUNDING' AND fee_currency IS DISTINCT FROM p.currency)
    THEN RAISE EXCEPTION 'Invalid ledger money' USING ERRCODE='23514'; END IF;
  effect_ref:='payment:'||p.id::text||':'||lower(expected_effect);
  content_hash:=encode(sha256(convert_to(concat_ws('|',p.id,expected_effect,p.provider_account_id,
    p.amount::numeric(19,4)::text,psp_fee::numeric(19,4)::text,hub_fee::numeric(19,4)::text),'UTF8')),'hex');
  SELECT * INTO previous FROM public.ledger_journals WHERE payment_id=p.id AND effect=expected_effect;
  IF FOUND THEN
    IF previous.fingerprint<>content_hash
      THEN RAISE EXCEPTION 'Conflicting ledger effect' USING ERRCODE='23505'; END IF;
    RETURN previous.id;
  END IF;
  IF expected_effect='FUNDING' AND NOT EXISTS(
    SELECT 1 FROM public.ledger_journals j WHERE j.payment_id=p.id AND j.effect='CAPTURE'
      AND j.book_id=b.id AND j.gross=p.amount AND j.provider_account_id=p.provider_account_id)
    THEN RAISE EXCEPTION 'Capture must precede funding' USING ERRCODE='23514'; END IF;
  target:=gen_random_uuid();
  INSERT INTO public.ledger_journals(id,platform_entity_id,environment,currency,book_id,organization_id,payment_id,
    merchant_provider_account_id,provider_account_id,effect,business_reference,fingerprint,evidence_event_id,
    gross,provider_fee,platform_fee,actor_id,service_grant_id,grant_version,correlation_id)
  VALUES(target,entity,env,p.currency,b.id,p.organization_id,p.id,p.merchant_provider_account_id,p.provider_account_id,
    expected_effect,effect_ref,content_hash,evidence,p.amount,psp_fee,hub_fee,
    NULLIF(current_setting('app.actor_id',true),'')::uuid,NULLIF(current_setting('app.service_grant_id',true),'')::uuid,
    NULLIF(current_setting('app.authorization_version',true),'')::bigint,
    current_setting('app.correlation_id',true));
  IF expected_effect='CAPTURE' THEN
    PERFORM public.ledger_append_line(target,1,'PSP_PENDING','DEBIT',p.amount);
    PERFORM public.ledger_append_line(target,2,'MERCHANT_PENDING','CREDIT',p.amount);
  ELSE
    PERFORM public.ledger_append_line(target,1,'PSP_AVAILABLE','DEBIT',p.amount-psp_fee);
    PERFORM public.ledger_append_line(target,2,'MERCHANT_PENDING','DEBIT',p.amount);
    PERFORM public.ledger_append_line(target,3,'PSP_PENDING','CREDIT',p.amount);
    PERFORM public.ledger_append_line(target,4,'MERCHANT_AVAILABLE','CREDIT',p.amount-psp_fee-hub_fee);
    PERFORM public.ledger_append_line(target,5,'FEE_INCOME','CREDIT',hub_fee);
  END IF;
  INSERT INTO public.audit_log(id,scope_kind,scope_id,platform_entity_id,environment,subject_id,action,result,actor_kind,actor_id,correlation_id)
    VALUES(gen_random_uuid(),'PLATFORM',entity,entity,env,target,'LEDGER_'||expected_effect,'SUCCESS','SERVICE',
      NULLIF(current_setting('app.actor_id',true),'')::uuid,current_setting('app.correlation_id',true));
  INSERT INTO public.outbox_events(id,scope_kind,scope_id,platform_entity_id,environment,event_type,schema_version,
    aggregate_type,aggregate_id,aggregate_version,actor_kind,actor_id,correlation_id,causation_id,payload)
    VALUES(gen_random_uuid(),'PLATFORM',entity,entity,env,'JOURNAL_POSTED',1,'JOURNAL',target,1,'SERVICE',
      NULLIF(current_setting('app.actor_id',true),'')::uuid,current_setting('app.correlation_id',true),e.id::text,
      jsonb_build_object('journalId',target,'organizationId',p.organization_id,'effect',expected_effect));
  RETURN target;
END $$;

CREATE FUNCTION ledger_post_capture(evidence uuid) RETURNS uuid
LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT public.ledger_post_event(evidence,'CAPTURE',NULL,0,0)
$$;
CREATE FUNCTION ledger_post_funding(evidence uuid,currency text,provider_fee numeric,platform_fee numeric) RETURNS uuid
LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
  SELECT public.ledger_post_event(evidence,'FUNDING',currency,provider_fee,platform_fee)
$$;
REVOKE ALL ON FUNCTION ledger_immutable(),ledger_entry_dimensions(),ledger_balanced(),ledger_source_immutable(),
  ledger_append_line(uuid,integer,text,text,numeric),ledger_post_event(uuid,text,text,numeric,numeric),
  ledger_post_capture(uuid),ledger_post_funding(uuid,text,numeric,numeric) FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION ledger_post_capture(uuid),ledger_post_funding(uuid,text,numeric,numeric) TO app_user;

ALTER TABLE ledger_journals ENABLE ROW LEVEL SECURITY;
ALTER TABLE ledger_journals FORCE ROW LEVEL SECURITY;
ALTER TABLE ledger_entries ENABLE ROW LEVEL SECURITY;
ALTER TABLE ledger_entries FORCE ROW LEVEL SECURITY;
CREATE POLICY ledger_journal_read ON ledger_journals FOR SELECT USING (
  platform_allowed(platform_entity_id,environment,'platform:treasury:read')
  OR platform_allowed(platform_entity_id,environment,'platform:ledger:post'));
CREATE POLICY ledger_entry_read ON ledger_entries FOR SELECT USING (
  platform_allowed(platform_entity_id,environment,'platform:treasury:read')
  OR platform_allowed(platform_entity_id,environment,'platform:ledger:post'));
REVOKE ALL ON ledger_journals,ledger_entries FROM PUBLIC,app_user,app_worker;
GRANT SELECT ON ledger_journals,ledger_entries TO app_user;

-- Rebuildable projections: no independently mutable balance column or cache.
CREATE VIEW ledger_account_balances WITH (security_barrier=true) AS
SELECT a.id,a.platform_entity_id,a.environment,a.currency,a.organization_id,a.provider_account_id,a.account_kind,
  COALESCE(sum(CASE WHEN (a.account_kind IN ('MERCHANT_PENDING','MERCHANT_AVAILABLE','MERCHANT_RISK_RESERVED',
    'MERCHANT_REFUND_RESERVED','MERCHANT_PAYOUT_RESERVED','FEE_INCOME'))=(e.side='CREDIT') THEN e.amount ELSE -e.amount END),0) AS balance,
  count(DISTINCT e.journal_id) AS posting_count,max(j.created_at) AS last_posted_at,statement_timestamp() AS as_of
FROM ledger_accounts a LEFT JOIN ledger_entries e ON e.account_id=a.id LEFT JOIN ledger_journals j ON j.id=e.journal_id
WHERE platform_allowed(a.platform_entity_id,a.environment,'platform:treasury:read')
  OR platform_allowed(a.platform_entity_id,a.environment,'platform:ledger:post')
GROUP BY a.id;
CREATE VIEW merchant_account_balances WITH (security_barrier=true) AS
SELECT a.id,a.organization_id,a.environment,a.currency,a.account_kind,
  COALESCE(sum(CASE WHEN (a.account_kind<>'MERCHANT_RECEIVABLE')=(e.side='CREDIT') THEN e.amount ELSE -e.amount END),0) AS balance,
  count(DISTINCT e.journal_id) AS posting_count,max(j.created_at) AS last_posted_at,statement_timestamp() AS as_of
FROM ledger_accounts a LEFT JOIN ledger_entries e ON e.account_id=a.id LEFT JOIN ledger_journals j ON j.id=e.journal_id
WHERE a.organization_id IS NOT NULL AND tenant_allowed(a.organization_id,a.environment,'org:ledger:read')
GROUP BY a.id;
GRANT SELECT ON ledger_account_balances,merchant_account_balances TO app_user;
