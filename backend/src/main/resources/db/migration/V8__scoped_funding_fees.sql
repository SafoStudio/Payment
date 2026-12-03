ALTER TABLE fee_agreements ADD COLUMN operation varchar(16) NOT NULL DEFAULT 'PAYIN' CHECK(operation='PAYIN');
ALTER TABLE fee_agreements ADD COLUMN priority integer NOT NULL DEFAULT 0 CHECK(priority>=0);
ALTER TABLE fee_agreements ADD COLUMN merchant_provider_account_id uuid;
ALTER TABLE fee_agreements ADD COLUMN enabled boolean NOT NULL DEFAULT true;
ALTER TABLE fee_agreements ADD COLUMN effective_from timestamptz NOT NULL DEFAULT '-infinity';
ALTER TABLE fee_agreements ADD COLUMN effective_until timestamptz;
ALTER TABLE fee_agreements ADD CHECK(effective_until IS NULL OR effective_until>effective_from);
ALTER TABLE fee_agreements ADD CHECK(fixed_amount<=999999999999999.9999 AND version>=0);
ALTER TABLE fee_agreements ADD FOREIGN KEY(organization_id,environment,merchant_provider_account_id)
  REFERENCES merchant_provider_accounts(organization_id,environment,id);
CREATE INDEX ix_fee_agreement_selection ON fee_agreements(organization_id,environment,currency,operation,priority)
  WHERE enabled;

CREATE FUNCTION fee_terms_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF (NEW.id,NEW.organization_id,NEW.environment,NEW.platform_entity_id,NEW.pricing_policy_id,
      NEW.currency,NEW.fixed_amount,NEW.percentage,NEW.version,NEW.operation,NEW.priority,
      NEW.merchant_provider_account_id,NEW.effective_from)
    IS DISTINCT FROM
     (OLD.id,OLD.organization_id,OLD.environment,OLD.platform_entity_id,OLD.pricing_policy_id,
      OLD.currency,OLD.fixed_amount,OLD.percentage,OLD.version,OLD.operation,OLD.priority,
      OLD.merchant_provider_account_id,OLD.effective_from)
    THEN RAISE EXCEPTION 'New fee terms require a new versioned agreement' USING ERRCODE='23514'; END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER fee_agreement_terms_immutable BEFORE UPDATE ON fee_agreements
  FOR EACH ROW EXECUTE FUNCTION fee_terms_immutable();
CREATE FUNCTION fee_payment_time_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF NEW.created_at IS DISTINCT FROM OLD.created_at
    THEN RAISE EXCEPTION 'Payment fee selection time is immutable' USING ERRCODE='23514'; END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER payment_fee_time_immutable BEFORE UPDATE OF created_at ON payments
  FOR EACH ROW EXECUTE FUNCTION fee_payment_time_immutable();
CREATE TRIGGER applied_fee_immutable BEFORE UPDATE OR DELETE ON fees
  FOR EACH ROW EXECUTE FUNCTION ledger_immutable();

ALTER TABLE ledger_journals ADD UNIQUE(organization_id,environment,id,payment_id,platform_entity_id,currency);
ALTER TABLE fees ADD UNIQUE(organization_id,environment,id,payment_id,platform_entity_id,currency);
CREATE TABLE funding_fee_applications (
  journal_id uuid PRIMARY KEY, fee_id uuid NOT NULL UNIQUE, organization_id uuid NOT NULL,
  environment varchar(8) NOT NULL, platform_entity_id uuid NOT NULL, payment_id uuid NOT NULL UNIQUE,
  currency varchar(3) NOT NULL, terms_at timestamptz NOT NULL,
  FOREIGN KEY(organization_id,environment,journal_id,payment_id,platform_entity_id,currency)
    REFERENCES ledger_journals(organization_id,environment,id,payment_id,platform_entity_id,currency),
  FOREIGN KEY(organization_id,environment,fee_id,payment_id,platform_entity_id,currency)
    REFERENCES fees(organization_id,environment,id,payment_id,platform_entity_id,currency)
);
CREATE TRIGGER funding_fee_immutable BEFORE UPDATE OR DELETE ON funding_fee_applications
  FOR EACH ROW EXECUTE FUNCTION ledger_immutable();

CREATE FUNCTION funding_fee_consistent() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE j public.ledger_journals; applied public.fees; terms public.fee_agreements;
  effective timestamptz; digits integer;
BEGIN
  IF TG_TABLE_NAME='ledger_journals' THEN j:=NEW;
  ELSE SELECT * INTO STRICT j FROM public.ledger_journals WHERE id=NEW.journal_id; END IF;
  IF j.effect<>'FUNDING' THEN
    IF TG_TABLE_NAME='funding_fee_applications' THEN
      RAISE EXCEPTION 'Fee application requires funding' USING ERRCODE='23514'; END IF;
    RETURN NULL;
  END IF;
  SELECT f.* INTO applied FROM public.fees f
    JOIN public.funding_fee_applications a ON a.fee_id=f.id WHERE a.journal_id=j.id;
  IF NOT FOUND THEN RAISE EXCEPTION 'Funding fee snapshot missing' USING ERRCODE='23514'; END IF;
  SELECT a.terms_at INTO effective FROM public.funding_fee_applications a WHERE a.journal_id=j.id;
  SELECT * INTO STRICT terms FROM public.fee_agreements WHERE id=applied.agreement_id;
  SELECT minor_units INTO STRICT digits FROM public.ledger_currencies WHERE currency=j.currency;
  IF applied.amount<>j.platform_fee
    OR (applied.organization_id,applied.environment,applied.payment_id,applied.platform_entity_id,applied.currency)
      IS DISTINCT FROM (j.organization_id,j.environment,j.payment_id,j.platform_entity_id,j.currency)
    OR applied.rule_snapshot->>'agreementId' IS DISTINCT FROM applied.agreement_id::text
    OR applied.rule_snapshot->>'pricingPolicyId' IS DISTINCT FROM terms.pricing_policy_id::text
    OR applied.rule_snapshot->>'version' IS DISTINCT FROM terms.version::text
    OR applied.rule_snapshot->>'fixed' IS DISTINCT FROM terms.fixed_amount::text
    OR applied.rule_snapshot->>'percentage' IS DISTINCT FROM terms.percentage::text
    OR applied.rule_snapshot->>'currency' IS DISTINCT FROM j.currency
    OR applied.rule_snapshot->>'rounding' IS DISTINCT FROM 'HALF_UP'
    OR applied.rule_snapshot->>'operation' IS DISTINCT FROM 'PAYIN'
    OR (applied.rule_snapshot->>'fee')::numeric IS DISTINCT FROM applied.amount
    OR (applied.rule_snapshot->>'gross')::numeric IS DISTINCT FROM j.gross
    OR round((applied.rule_snapshot->>'fixed')::numeric+j.gross*(applied.rule_snapshot->>'percentage')::numeric/100,digits)
      IS DISTINCT FROM applied.amount
    OR (applied.rule_snapshot->>'termsAt')::timestamptz IS DISTINCT FROM effective
    OR effective IS DISTINCT FROM (SELECT created_at FROM public.payments WHERE id=j.payment_id)
    THEN RAISE EXCEPTION 'Funding fee snapshot mismatch' USING ERRCODE='23514'; END IF;
  RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER journal_fee_required AFTER INSERT ON ledger_journals
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION funding_fee_consistent();
CREATE CONSTRAINT TRIGGER funding_fee_matches AFTER INSERT ON funding_fee_applications
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION funding_fee_consistent();

-- Remove caller-selected platform fees. No legacy overload remains.
DROP FUNCTION ledger_post_funding(uuid,text,numeric,numeric);
CREATE FUNCTION ledger_post_funding(evidence uuid,fee_currency text,psp_fee numeric) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE entity uuid:=NULLIF(current_setting('app.platform_entity_id',true),'')::uuid;
  env text:=current_setting('app.environment',true); e public.outbox_events; p public.payments;
  agreement public.fee_agreements; saved public.fees; current_grant public.service_grants;
  target uuid; fee_id uuid; digits integer; hub_fee numeric; snapshot jsonb;
BEGIN
  IF current_setting('app.actor_kind',true) IS DISTINCT FROM 'SERVICE'
    OR public.platform_allowed(entity,env,'platform:ledger:post') IS NOT TRUE
    THEN RAISE EXCEPTION 'Funding fee selection denied' USING ERRCODE='42501'; END IF;
  SELECT * INTO e FROM public.outbox_events WHERE id=evidence;
  IF NOT FOUND OR e.scope_kind<>'ORGANIZATION' OR e.environment<>env OR e.aggregate_type<>'PAYMENT'
    OR e.schema_version<>1 OR e.event_type<>'PAYMENT_FUNDING_CONFIRMED'
    THEN RAISE EXCEPTION 'Invalid funding evidence' USING ERRCODE='23514'; END IF;
  SELECT * INTO p FROM public.payments WHERE id=e.aggregate_id AND organization_id=e.organization_id
    AND environment=env AND platform_entity_id=entity;
  IF NOT FOUND THEN RAISE EXCEPTION 'Funding source outside platform scope' USING ERRCODE='42501'; END IF;
  PERFORM 1 FROM public.books WHERE platform_entity_id=entity AND environment=env AND currency=p.currency FOR UPDATE;
  IF NOT FOUND THEN RAISE EXCEPTION 'Funding book unavailable' USING ERRCODE='23514'; END IF;
  SELECT * INTO STRICT p FROM public.payments src WHERE src.id=p.id FOR SHARE;
  SELECT * INTO current_grant FROM public.service_grants g
    WHERE g.id=NULLIF(current_setting('app.service_grant_id',true),'')::uuid FOR SHARE;
  IF NOT FOUND OR current_grant.expires_at<=clock_timestamp()
    OR public.platform_allowed(entity,env,'platform:ledger:post') IS NOT TRUE
    THEN RAISE EXCEPTION 'Funding grant changed while waiting' USING ERRCODE='42501'; END IF;
  SELECT f.* INTO saved FROM public.funding_fee_applications a JOIN public.fees f ON f.id=a.fee_id
    WHERE a.payment_id=p.id;
  IF FOUND THEN
    RETURN public.ledger_post_event(evidence,'FUNDING',fee_currency,psp_fee,saved.amount);
  END IF;
  IF EXISTS(SELECT 1 FROM public.ledger_journals WHERE payment_id=p.id AND effect='FUNDING')
    THEN RAISE EXCEPTION 'Funding journal has no applied snapshot' USING ERRCODE='23514'; END IF;
  SELECT * INTO agreement FROM public.fee_agreements a
    WHERE a.organization_id=p.organization_id AND a.platform_entity_id=entity AND a.environment=env
      AND a.currency=p.currency AND a.operation='PAYIN' AND a.enabled
      AND (a.merchant_provider_account_id IS NULL OR a.merchant_provider_account_id=p.merchant_provider_account_id)
      AND a.effective_from<=p.created_at AND (a.effective_until IS NULL OR p.created_at<a.effective_until)
    ORDER BY a.priority,(a.merchant_provider_account_id IS NOT NULL) DESC,a.effective_from DESC,a.id
    LIMIT 1 FOR SHARE;
  IF NOT FOUND THEN RAISE EXCEPTION 'No scoped fee agreement' USING ERRCODE='23514'; END IF;
  IF EXISTS(SELECT 1 FROM public.fee_agreements a WHERE a.id<>agreement.id
    AND a.organization_id=p.organization_id AND a.platform_entity_id=entity AND a.environment=env
    AND a.currency=p.currency AND a.operation='PAYIN' AND a.enabled
    AND a.priority=agreement.priority AND a.effective_from=agreement.effective_from
    AND (a.merchant_provider_account_id IS NOT NULL)=(agreement.merchant_provider_account_id IS NOT NULL)
    AND (a.merchant_provider_account_id IS NULL OR a.merchant_provider_account_id=p.merchant_provider_account_id)
    AND a.effective_from<=p.created_at AND (a.effective_until IS NULL OR p.created_at<a.effective_until))
    THEN RAISE EXCEPTION 'Ambiguous scoped fee agreement' USING ERRCODE='23514'; END IF;
  SELECT minor_units INTO digits FROM public.ledger_currencies WHERE currency=p.currency;
  IF digits IS NULL THEN RAISE EXCEPTION 'Unsupported funding currency' USING ERRCODE='23514'; END IF;
  hub_fee:=round(agreement.fixed_amount+p.amount*agreement.percentage/100,digits);
  target:=public.ledger_post_event(evidence,'FUNDING',fee_currency,psp_fee,hub_fee);
  snapshot:=jsonb_build_object('agreementId',agreement.id,'pricingPolicyId',agreement.pricing_policy_id,'version',agreement.version::text,
    'currency',p.currency,'operation','PAYIN','fixed',agreement.fixed_amount::text,
    'percentage',agreement.percentage::text,'rounding','HALF_UP',
    'gross',round(p.amount,digits)::text,'fee',hub_fee::text,'priority',agreement.priority,
    'merchantProviderAccountId',agreement.merchant_provider_account_id,
    'effectiveFrom',agreement.effective_from::text,'effectiveUntil',agreement.effective_until::text,
    'termsAt',p.created_at::text);
  fee_id:=gen_random_uuid();
  INSERT INTO public.fees(id,organization_id,environment,platform_entity_id,payment_id,agreement_id,currency,amount,rule_snapshot)
    VALUES(fee_id,p.organization_id,env,entity,p.id,agreement.id,p.currency,hub_fee,snapshot);
  INSERT INTO public.funding_fee_applications(journal_id,fee_id,organization_id,environment,platform_entity_id,payment_id,currency,terms_at)
    VALUES(target,fee_id,p.organization_id,env,entity,p.id,p.currency,p.created_at);
  RETURN target;
END $$;
REVOKE ALL ON FUNCTION fee_terms_immutable(),fee_payment_time_immutable(),funding_fee_consistent(),ledger_post_funding(uuid,text,numeric)
  FROM PUBLIC,app_user,app_worker;
GRANT EXECUTE ON FUNCTION ledger_post_funding(uuid,text,numeric) TO app_user;
ALTER TABLE funding_fee_applications ENABLE ROW LEVEL SECURITY;
ALTER TABLE funding_fee_applications FORCE ROW LEVEL SECURITY;
CREATE POLICY funding_fee_read ON funding_fee_applications FOR SELECT USING (
  tenant_allowed(organization_id,environment,'org:fee:read')
  OR platform_allowed(platform_entity_id,environment,'platform:ledger:post')
  OR platform_allowed(platform_entity_id,environment,'platform:treasury:read'));
REVOKE ALL ON funding_fee_applications FROM PUBLIC,app_user,app_worker;
GRANT SELECT ON funding_fee_applications TO app_user;
