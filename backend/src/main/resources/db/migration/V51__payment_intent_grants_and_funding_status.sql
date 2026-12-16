-- The runtime role creates intents. Execution state and timestamps start at their database defaults.
REVOKE INSERT ON public.payments FROM app_user;
GRANT INSERT (id, organization_id, environment, merchant_provider_account_id,
              platform_entity_id, provider_account_id, amount, currency)
  ON public.payments TO app_user;

CREATE OR REPLACE VIEW public.payment_execution_facts WITH (security_barrier=true) AS
SELECT o.id AS operation_id, o.organization_id, o.environment, o.payment_id, o.state,
       o.accounting_status, o.review_required, o.capture_journal_id,
       EXISTS (
         SELECT 1 FROM public.ledger_active_payment_journals j
         WHERE j.payment_id=o.payment_id AND j.effect='FUNDING'
       ) AS funding_confirmed,
       CASE WHEN o.state='CUSTOMER_ACTION' THEN (
         SELECT a.action_url FROM public.payment_customer_actions a WHERE a.operation_id=o.id
         ORDER BY a.created_at DESC, a.attempt_version DESC LIMIT 1
       ) ELSE NULL END AS customer_action_url
FROM public.payment_operations o
WHERE public.tenant_allowed(o.organization_id,o.environment,'org:payment:read')
   OR public.platform_allowed(o.platform_entity_id,o.environment,'platform:payment:execute');
