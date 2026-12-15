SET LOCAL lock_timeout = '2s';

-- API key pages use ix_merchant_api_key_page for their creation-time ordering.
DROP INDEX public.ix_merchant_api_key_metadata;

-- Each table has a primary key on id. No foreign key targets these combinations.
ALTER TABLE public.fee_agreements
  DROP CONSTRAINT fee_agreements_organization_id_environment_id_key,
  DROP CONSTRAINT fee_agreements_organization_id_environment_id_currency_key;

ALTER TABLE public.payments
  DROP CONSTRAINT payments_organization_id_environment_id_currency_key;

ALTER TABLE public.worker_tasks
  DROP CONSTRAINT worker_tasks_scope_kind_scope_id_environment_id_key;
