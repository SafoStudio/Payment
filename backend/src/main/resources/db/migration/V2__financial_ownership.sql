CREATE TABLE platform_entities (
  id uuid PRIMARY KEY, name varchar(160) NOT NULL, created_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE providers (
  id uuid PRIMARY KEY, code varchar(40) NOT NULL UNIQUE, adapter_key varchar(80) NOT NULL,
  sandbox_only boolean NOT NULL DEFAULT false, UNIQUE(id,sandbox_only)
);
CREATE TABLE provider_accounts (
  id uuid PRIMARY KEY, platform_entity_id uuid NOT NULL REFERENCES platform_entities(id),
  environment varchar(8) NOT NULL CHECK (environment IN ('SANDBOX','LIVE')),
  provider_id uuid NOT NULL, sandbox_only boolean NOT NULL, region varchar(40) NOT NULL,
  status varchar(16) NOT NULL DEFAULT 'DISABLED' CHECK (status IN ('ACTIVE','DISABLED')),
  sales_enabled boolean NOT NULL DEFAULT false, refunds_enabled boolean NOT NULL DEFAULT false,
  version bigint NOT NULL DEFAULT 0,
  FOREIGN KEY(provider_id,sandbox_only) REFERENCES providers(id,sandbox_only),
  CHECK (environment='SANDBOX' OR NOT sandbox_only),
  UNIQUE(platform_entity_id,environment,id)
);
CREATE TABLE provider_credentials (
  platform_entity_id uuid NOT NULL, environment varchar(8) NOT NULL,
  provider_account_id uuid NOT NULL, credential_key varchar(80) NOT NULL,
  ciphertext text NOT NULL, key_version integer NOT NULL CHECK(key_version>0),
  version bigint NOT NULL DEFAULT 0, updated_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY(platform_entity_id,environment,provider_account_id,credential_key),
  FOREIGN KEY(platform_entity_id,environment,provider_account_id)
    REFERENCES provider_accounts(platform_entity_id,environment,id)
);
CREATE TABLE merchant_provider_accounts (
  id uuid PRIMARY KEY, organization_id uuid NOT NULL REFERENCES organizations(id),
  environment varchar(8) NOT NULL, platform_entity_id uuid NOT NULL,
  provider_account_id uuid NOT NULL, external_merchant_ref varchar(255),
  verification_status varchar(16) NOT NULL DEFAULT 'PENDING' CHECK(verification_status IN ('PENDING','VERIFIED','REJECTED')),
  sales_enabled boolean NOT NULL DEFAULT false, refunds_enabled boolean NOT NULL DEFAULT false,
  version bigint NOT NULL DEFAULT 0,
  FOREIGN KEY(platform_entity_id,environment,provider_account_id)
    REFERENCES provider_accounts(platform_entity_id,environment,id),
  UNIQUE(organization_id,environment,id),
  UNIQUE(provider_account_id,external_merchant_ref),
  UNIQUE(organization_id,environment,id,platform_entity_id,provider_account_id)
);
CREATE TABLE books (
  id uuid PRIMARY KEY, platform_entity_id uuid NOT NULL REFERENCES platform_entities(id),
  environment varchar(8) NOT NULL CHECK(environment IN ('SANDBOX','LIVE')),
  currency varchar(3) NOT NULL CHECK(currency ~ '^[A-Z]{3}$'),
  UNIQUE(platform_entity_id,environment,currency),
  UNIQUE(platform_entity_id,environment,currency,id)
);
-- One canonical book; organization attribution is never a duplicate PSP asset.
CREATE TABLE ledger_accounts (
  id uuid PRIMARY KEY, platform_entity_id uuid NOT NULL, environment varchar(8) NOT NULL,
  currency varchar(3) NOT NULL, book_id uuid NOT NULL,
  organization_id uuid REFERENCES organizations(id), code varchar(40) NOT NULL,
  account_kind varchar(32) NOT NULL CHECK(account_kind IN (
    'PSP_PENDING','PSP_AVAILABLE','BANK','MERCHANT_PENDING','MERCHANT_AVAILABLE',
    'MERCHANT_RISK_RESERVED','MERCHANT_REFUND_RESERVED','MERCHANT_PAYOUT_RESERVED',
    'MERCHANT_RECEIVABLE','FEE_INCOME','FEE_EXPENSE')),
  CHECK ((account_kind LIKE 'MERCHANT_%') = (organization_id IS NOT NULL)),
  FOREIGN KEY(platform_entity_id,environment,currency,book_id)
    REFERENCES books(platform_entity_id,environment,currency,id),
  UNIQUE NULLS NOT DISTINCT(book_id,organization_id,code),
  UNIQUE(platform_entity_id,environment,currency,book_id,id)
);
CREATE TABLE payments (
  id uuid PRIMARY KEY, organization_id uuid NOT NULL REFERENCES organizations(id),
  environment varchar(8) NOT NULL, merchant_provider_account_id uuid NOT NULL,
  platform_entity_id uuid NOT NULL, provider_account_id uuid NOT NULL,
  amount numeric(19,4) NOT NULL CHECK(amount>0), currency varchar(3) NOT NULL CHECK(currency ~ '^[A-Z]{3}$'),
  status varchar(24) NOT NULL DEFAULT 'CREATED' CHECK(status IN ('CREATED','PENDING','SUCCEEDED','FAILED','CANCELLED','UNKNOWN')),
  version bigint NOT NULL DEFAULT 0, created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY(organization_id,environment,merchant_provider_account_id,platform_entity_id,provider_account_id)
    REFERENCES merchant_provider_accounts(organization_id,environment,id,platform_entity_id,provider_account_id),
  UNIQUE(organization_id,environment,id),
  UNIQUE(organization_id,environment,id,currency),
  UNIQUE(organization_id,environment,id,platform_entity_id,currency),
  UNIQUE(organization_id,environment,id,merchant_provider_account_id,platform_entity_id,provider_account_id,currency)
);
CREATE INDEX ix_payment_page ON payments(organization_id,environment,created_at DESC,id DESC);
CREATE TABLE refunds (
  id uuid PRIMARY KEY, organization_id uuid NOT NULL, environment varchar(8) NOT NULL,
  payment_id uuid NOT NULL, merchant_provider_account_id uuid NOT NULL,
  platform_entity_id uuid NOT NULL, provider_account_id uuid NOT NULL,
  currency varchar(3) NOT NULL, amount numeric(19,4) NOT NULL CHECK(amount>0),
  status varchar(24) NOT NULL DEFAULT 'REQUESTED' CHECK(status IN ('REQUESTED','PENDING','SUCCEEDED','FAILED','UNKNOWN')),
  version bigint NOT NULL DEFAULT 0, created_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY(organization_id,environment,payment_id,merchant_provider_account_id,platform_entity_id,provider_account_id,currency)
    REFERENCES payments(organization_id,environment,id,merchant_provider_account_id,platform_entity_id,provider_account_id,currency),
  UNIQUE(organization_id,environment,id)
);
CREATE INDEX ix_refund_parent ON refunds(organization_id,environment,payment_id,created_at DESC,id DESC);
CREATE TABLE routing_rules (
  id uuid PRIMARY KEY, organization_id uuid NOT NULL, environment varchar(8) NOT NULL,
  merchant_provider_account_id uuid NOT NULL, method varchar(40) NOT NULL,
  currency varchar(3) NOT NULL CHECK(currency ~ '^[A-Z]{3}$'),
  priority integer NOT NULL CHECK(priority>=0), enabled boolean NOT NULL DEFAULT false, version bigint NOT NULL DEFAULT 0,
  FOREIGN KEY(organization_id,environment,merchant_provider_account_id)
    REFERENCES merchant_provider_accounts(organization_id,environment,id),
  UNIQUE(organization_id,environment,method,currency,merchant_provider_account_id)
);
CREATE INDEX ix_routing_lookup ON routing_rules(organization_id,environment,method,currency,priority,id) WHERE enabled;
CREATE TABLE pricing_policies (
  id uuid PRIMARY KEY, platform_entity_id uuid NOT NULL REFERENCES platform_entities(id),
  environment varchar(8) NOT NULL CHECK(environment IN ('SANDBOX','LIVE')),
  code varchar(80) NOT NULL, version bigint NOT NULL DEFAULT 0,
  UNIQUE(platform_entity_id,environment,code,version), UNIQUE(platform_entity_id,environment,id)
);
CREATE TABLE fee_agreements (
  id uuid PRIMARY KEY, organization_id uuid NOT NULL REFERENCES organizations(id), environment varchar(8) NOT NULL,
  platform_entity_id uuid NOT NULL, pricing_policy_id uuid NOT NULL,
  currency varchar(3) NOT NULL CHECK(currency ~ '^[A-Z]{3}$'),
  fixed_amount numeric(19,4) NOT NULL CHECK(fixed_amount>=0),
  percentage numeric(9,6) NOT NULL CHECK(percentage BETWEEN 0 AND 100), version bigint NOT NULL DEFAULT 0,
  FOREIGN KEY(platform_entity_id,environment,pricing_policy_id) REFERENCES pricing_policies(platform_entity_id,environment,id),
  UNIQUE(organization_id,environment,id), UNIQUE(organization_id,environment,id,currency),
  UNIQUE(organization_id,environment,id,platform_entity_id,currency)
);
CREATE TABLE fees (
  id uuid PRIMARY KEY, organization_id uuid NOT NULL, environment varchar(8) NOT NULL,
  platform_entity_id uuid NOT NULL,
  payment_id uuid NOT NULL, agreement_id uuid NOT NULL, currency varchar(3) NOT NULL,
  amount numeric(19,4) NOT NULL CHECK(amount>=0), rule_snapshot jsonb NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY(organization_id,environment,payment_id,platform_entity_id,currency) REFERENCES payments(organization_id,environment,id,platform_entity_id,currency),
  FOREIGN KEY(organization_id,environment,agreement_id,platform_entity_id,currency) REFERENCES fee_agreements(organization_id,environment,id,platform_entity_id,currency),
  UNIQUE(organization_id,environment,payment_id,agreement_id)
);
CREATE TABLE idempotency_keys (
  organization_id uuid NOT NULL REFERENCES organizations(id), environment varchar(8) NOT NULL CHECK(environment IN ('SANDBOX','LIVE')),
  operation varchar(80) NOT NULL, idempotency_key varchar(200) NOT NULL,
  request_fingerprint varchar(64) NOT NULL CHECK(request_fingerprint ~ '^[0-9a-f]{64}$'),
  status varchar(16) NOT NULL DEFAULT 'PROCESSING' CHECK(status IN ('PROCESSING','SUCCEEDED')),
  response jsonb, expires_at timestamptz NOT NULL, created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY(organization_id,environment,operation,idempotency_key),
  CHECK((status='PROCESSING' AND response IS NULL) OR (status='SUCCEEDED' AND response IS NOT NULL))
);
CREATE INDEX ix_idempotency_expiry ON idempotency_keys(organization_id,environment,expires_at);
CREATE TABLE outbox_events (
  id uuid PRIMARY KEY,
  scope_kind varchar(16) NOT NULL CHECK (scope_kind IN ('ORGANIZATION','PLATFORM')),
  scope_id uuid NOT NULL, organization_id uuid REFERENCES organizations(id),
  platform_entity_id uuid REFERENCES platform_entities(id),
  environment varchar(8) NOT NULL CHECK (environment IN ('SANDBOX','LIVE')),
  CHECK ((scope_kind='ORGANIZATION' AND organization_id IS NOT NULL AND scope_id=organization_id AND platform_entity_id IS NULL)
    OR (scope_kind='PLATFORM' AND platform_entity_id IS NOT NULL AND scope_id=platform_entity_id AND organization_id IS NULL)),
  event_type varchar(100) NOT NULL, schema_version integer NOT NULL CHECK(schema_version>0),
  aggregate_type varchar(80) NOT NULL, aggregate_id uuid NOT NULL, aggregate_version bigint NOT NULL CHECK(aggregate_version>=0),
  actor_kind varchar(16) NOT NULL CHECK(actor_kind IN ('USER','API_KEY','SERVICE')), actor_id uuid NOT NULL,
  correlation_id varchar(128) NOT NULL, causation_id varchar(128), payload jsonb NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE(scope_kind,scope_id,environment,id),
  UNIQUE(scope_kind,scope_id,environment,aggregate_type,aggregate_id,aggregate_version,event_type)
);
CREATE INDEX ix_outbox_page ON outbox_events(scope_kind,scope_id,environment,created_at,id);
CREATE TABLE service_grants (
  id uuid PRIMARY KEY,
  scope_kind varchar(16) NOT NULL CHECK (scope_kind IN ('ORGANIZATION','PLATFORM')),
  scope_id uuid NOT NULL, organization_id uuid REFERENCES organizations(id),
  platform_entity_id uuid REFERENCES platform_entities(id),
  environment varchar(8) NOT NULL CHECK (environment IN ('SANDBOX','LIVE')),
  CHECK ((scope_kind='ORGANIZATION' AND organization_id IS NOT NULL AND scope_id=organization_id AND platform_entity_id IS NULL)
    OR (scope_kind='PLATFORM' AND platform_entity_id IS NOT NULL AND scope_id=platform_entity_id AND organization_id IS NULL)),
  service_id uuid NOT NULL, permissions text[] NOT NULL CHECK(cardinality(permissions)>0),
  version bigint NOT NULL DEFAULT 0, expires_at timestamptz NOT NULL, revoked_at timestamptz,
  UNIQUE(scope_kind,scope_id,environment,id,service_id)
);
-- Queue identities are provisioned explicitly by the migration owner, never over HTTP.
CREATE TABLE worker_assignments (
  login_role name NOT NULL, service_id uuid NOT NULL, PRIMARY KEY(login_role,service_id)
);
CREATE TABLE worker_tasks (
  id uuid PRIMARY KEY,
  scope_kind varchar(16) NOT NULL CHECK (scope_kind IN ('ORGANIZATION','PLATFORM')),
  scope_id uuid NOT NULL, organization_id uuid REFERENCES organizations(id),
  platform_entity_id uuid REFERENCES platform_entities(id),
  environment varchar(8) NOT NULL CHECK (environment IN ('SANDBOX','LIVE')),
  CHECK ((scope_kind='ORGANIZATION' AND organization_id IS NOT NULL AND scope_id=organization_id AND platform_entity_id IS NULL)
    OR (scope_kind='PLATFORM' AND platform_entity_id IS NOT NULL AND scope_id=platform_entity_id AND organization_id IS NULL)),
  task_kind varchar(16) NOT NULL CHECK(task_kind IN ('SAGA','OUTBOX')),
  task_type varchar(100) NOT NULL, aggregate_id uuid NOT NULL,
  event_id uuid, service_grant_id uuid NOT NULL, service_id uuid NOT NULL,
  payload jsonb NOT NULL, schema_version integer NOT NULL CHECK(schema_version>0),
  current_step varchar(80) NOT NULL DEFAULT 'INITIATE', state jsonb NOT NULL DEFAULT '{}'::jsonb,
  last_error_code varchar(80),
  correlation_id varchar(128) NOT NULL, causation_id varchar(128),
  status varchar(16) NOT NULL DEFAULT 'PENDING' CHECK(status IN ('PENDING','LEASED','DONE','DEAD')),
  next_attempt_at timestamptz NOT NULL DEFAULT now(), attempts integer NOT NULL DEFAULT 0 CHECK(attempts>=0),
  lease_token uuid, lease_until timestamptz, fence bigint NOT NULL DEFAULT 0 CHECK(fence>=0),
  created_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY(scope_kind,scope_id,environment,event_id) REFERENCES outbox_events(scope_kind,scope_id,environment,id),
  FOREIGN KEY(scope_kind,scope_id,environment,service_grant_id,service_id)
    REFERENCES service_grants(scope_kind,scope_id,environment,id,service_id),
  CHECK((task_kind='OUTBOX') = (event_id IS NOT NULL)),
  CHECK((status='LEASED' AND lease_token IS NOT NULL AND lease_until IS NOT NULL)
    OR (status<>'LEASED' AND lease_token IS NULL AND lease_until IS NULL)),
  UNIQUE(scope_kind,scope_id,environment,id),
  UNIQUE NULLS NOT DISTINCT(scope_kind,scope_id,environment,task_kind,task_type,aggregate_id,event_id)
);
CREATE INDEX ix_worker_claim ON worker_tasks(service_id,task_kind,next_attempt_at,created_at,id) WHERE status IN ('PENDING','LEASED');
CREATE TABLE audit_log (
  id uuid PRIMARY KEY,
  scope_kind varchar(16) NOT NULL CHECK (scope_kind IN ('ORGANIZATION','PLATFORM')),
  scope_id uuid NOT NULL, organization_id uuid REFERENCES organizations(id),
  platform_entity_id uuid REFERENCES platform_entities(id),
  environment varchar(8) NOT NULL CHECK (environment IN ('SANDBOX','LIVE')),
  CHECK ((scope_kind='ORGANIZATION' AND organization_id IS NOT NULL AND scope_id=organization_id AND platform_entity_id IS NULL)
    OR (scope_kind='PLATFORM' AND platform_entity_id IS NOT NULL AND scope_id=platform_entity_id AND organization_id IS NULL)),
  subject_id uuid NOT NULL, action varchar(100) NOT NULL, result text NOT NULL,
  actor_kind varchar(16) NOT NULL CHECK(actor_kind IN ('USER','API_KEY','SERVICE')), actor_id uuid NOT NULL,
  correlation_id varchar(128) NOT NULL, causation_id varchar(128), event_id uuid,
  created_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY(scope_kind,scope_id,environment,event_id) REFERENCES outbox_events(scope_kind,scope_id,environment,id),
  UNIQUE(scope_kind,scope_id,environment,event_id,action)
);
CREATE INDEX ix_audit_page ON audit_log(scope_kind,scope_id,environment,created_at DESC,id DESC);
CREATE TABLE notifications (
  id uuid PRIMARY KEY, organization_id uuid NOT NULL, environment varchar(8) NOT NULL,
  recipient_id uuid NOT NULL, scope_kind varchar(16) NOT NULL DEFAULT 'ORGANIZATION' CHECK(scope_kind='ORGANIZATION'),
  event_id uuid NOT NULL, message text NOT NULL, read_at timestamptz, created_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY(organization_id,recipient_id) REFERENCES organization_memberships(organization_id,user_id),
  FOREIGN KEY(scope_kind,organization_id,environment,event_id) REFERENCES outbox_events(scope_kind,scope_id,environment,id),
  UNIQUE(organization_id,environment,event_id,recipient_id)
);
CREATE INDEX ix_notification_page ON notifications(organization_id,environment,recipient_id,created_at DESC,id DESC);
