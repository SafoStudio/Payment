-- Identity and organization ownership are separate. Legacy financial data is
-- retained; its endpoints/workers stay closed until the scoped financial cutover.
DO $$
BEGIN
  IF EXISTS (SELECT lower(btrim(email)) FROM users GROUP BY lower(btrim(email)) HAVING count(*) > 1) THEN
    RAISE EXCEPTION 'Canonical email conflicts require explicit identity mapping before migration';
  END IF;
END $$;
UPDATE users SET email = lower(btrim(email));
ALTER TABLE users ADD COLUMN email_verified_at timestamptz,
                  ADD COLUMN auth_version bigint NOT NULL DEFAULT 0 CHECK (auth_version >= 0);
ALTER TABLE user_entities ALTER COLUMN name TYPE varchar(255);
UPDATE user_entities SET name = lower(btrim(name));
CREATE UNIQUE INDEX uq_passkey_username ON user_entities (name);

CREATE TABLE platform_user_roles (
  user_id uuid NOT NULL REFERENCES users(id),
  role varchar(32) NOT NULL CHECK (role IN ('PLATFORM_ADMIN','PLATFORM_SUPPORT','PLATFORM_FINANCE','PLATFORM_RISK')),
  PRIMARY KEY (user_id, role)
);
INSERT INTO platform_user_roles (user_id, role)
SELECT ur.user_id, 'PLATFORM_' || r.code FROM user_roles ur JOIN roles r ON r.id = ur.role_id
WHERE r.code IN ('ADMIN', 'SUPPORT');
DROP TABLE user_roles, role_permissions, permissions, roles;

CREATE TABLE identity_tokens (
  id uuid PRIMARY KEY,
  user_id uuid NOT NULL REFERENCES users(id),
  purpose varchar(24) NOT NULL CHECK (purpose IN ('VERIFY_EMAIL','RESET_PASSWORD')),
  token_hash varchar(64) NOT NULL UNIQUE,
  expires_at timestamptz NOT NULL,
  consumed_at timestamptz,
  revoked_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ix_identity_tokens_user ON identity_tokens (user_id, purpose);

CREATE TABLE organizations (
  id uuid PRIMARY KEY,
  name varchar(160) NOT NULL CHECK (length(btrim(name)) BETWEEN 2 AND 160),
  status varchar(16) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','SUSPENDED','CLOSED')),
  created_by uuid NOT NULL REFERENCES users(id),
  version bigint NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE organization_memberships (
  id uuid PRIMARY KEY,
  organization_id uuid NOT NULL REFERENCES organizations(id),
  user_id uuid NOT NULL REFERENCES users(id),
  role varchar(16) NOT NULL CHECK (role IN ('OWNER','ADMIN','FINANCE','DEVELOPER','VIEWER')),
  status varchar(16) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','SUSPENDED','REMOVED')),
  version bigint NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (organization_id, user_id),
  CHECK (role <> 'OWNER' OR status = 'ACTIVE')
);
CREATE UNIQUE INDEX uq_organization_owner ON organization_memberships (organization_id) WHERE role = 'OWNER';
CREATE INDEX ix_membership_user ON organization_memberships (user_id, status, organization_id);
CREATE TABLE organization_invitations (
  id uuid PRIMARY KEY,
  organization_id uuid NOT NULL REFERENCES organizations(id),
  email varchar(255) NOT NULL CHECK (email = lower(btrim(email))),
  role varchar(16) NOT NULL CHECK (role IN ('ADMIN','FINANCE','DEVELOPER','VIEWER')),
  status varchar(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','ACCEPTED','REVOKED','EXPIRED')),
  token_hash varchar(64) NOT NULL UNIQUE,
  invited_by uuid NOT NULL REFERENCES users(id),
  accepted_by uuid REFERENCES users(id),
  expires_at timestamptz NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uq_pending_invitation ON organization_invitations (organization_id, email) WHERE status = 'PENDING';
CREATE INDEX ix_invitations_org ON organization_invitations (organization_id, created_at DESC);

CREATE FUNCTION enforce_organization_owner() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, public AS $$
DECLARE org_id uuid;
BEGIN
  IF TG_TABLE_NAME = 'organizations' THEN org_id := COALESCE(NEW.id, OLD.id);
  ELSE org_id := COALESCE(NEW.organization_id, OLD.organization_id); END IF;
  IF EXISTS (SELECT 1 FROM public.organizations WHERE id = org_id)
     AND (SELECT count(*) FROM public.organization_memberships WHERE organization_id = org_id AND role = 'OWNER' AND status = 'ACTIVE') <> 1 THEN
    RAISE EXCEPTION 'Organization must have exactly one active owner' USING ERRCODE = '23514';
  END IF;
  RETURN NULL;
END $$;
REVOKE ALL ON FUNCTION enforce_organization_owner() FROM PUBLIC;
CREATE CONSTRAINT TRIGGER organization_owner_required AFTER INSERT OR UPDATE ON organizations
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION enforce_organization_owner();
CREATE CONSTRAINT TRIGGER membership_owner_required AFTER INSERT OR UPDATE OR DELETE ON organization_memberships
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION enforce_organization_owner();

CREATE FUNCTION protect_owner_identity() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, public AS $$
BEGIN
  IF NEW.status = 'DELETED' AND EXISTS (SELECT 1 FROM public.organization_memberships WHERE user_id = NEW.id AND role = 'OWNER') THEN
    RAISE EXCEPTION 'Transfer organization ownership before deleting identity' USING ERRCODE = '23514';
  END IF;
  RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION protect_owner_identity() FROM PUBLIC;
CREATE TRIGGER protect_owner_identity BEFORE UPDATE OF status ON users
  FOR EACH ROW EXECUTE FUNCTION protect_owner_identity();

ALTER TABLE audit_log ADD COLUMN organization_id uuid REFERENCES organizations(id),
                      ADD COLUMN actor_kind varchar(16) NOT NULL DEFAULT 'USER',
                      ADD COLUMN correlation_id varchar(128);
CREATE INDEX ix_audit_organization ON audit_log (organization_id, created_at DESC, id);

ALTER TABLE organizations ENABLE ROW LEVEL SECURITY;
ALTER TABLE organizations FORCE ROW LEVEL SECURITY;
ALTER TABLE organization_memberships ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization_memberships FORCE ROW LEVEL SECURITY;
ALTER TABLE organization_invitations ENABLE ROW LEVEL SECURITY;
ALTER TABLE organization_invitations FORCE ROW LEVEL SECURITY;

-- Non-recursive identity bootstrap: membership/invitation self policies do not
-- query organizations. Verified service code installs org context after access checks.
CREATE POLICY membership_select ON organization_memberships FOR SELECT USING (
  user_id = NULLIF(current_setting('app.current_user_id', true), '')::uuid
  OR organization_id = NULLIF(current_setting('app.organization_id', true), '')::uuid
);
CREATE POLICY membership_insert ON organization_memberships FOR INSERT WITH CHECK (
  organization_id = NULLIF(current_setting('app.organization_id', true), '')::uuid
);
CREATE POLICY membership_update ON organization_memberships FOR UPDATE USING (
  organization_id = NULLIF(current_setting('app.organization_id', true), '')::uuid
) WITH CHECK (organization_id = NULLIF(current_setting('app.organization_id', true), '')::uuid);
CREATE POLICY invitation_select ON organization_invitations FOR SELECT USING (
  organization_id = NULLIF(current_setting('app.organization_id', true), '')::uuid
  OR email = NULLIF(current_setting('app.current_email', true), '')
);
CREATE POLICY invitation_insert ON organization_invitations FOR INSERT WITH CHECK (
  organization_id = NULLIF(current_setting('app.organization_id', true), '')::uuid
);
CREATE POLICY invitation_update ON organization_invitations FOR UPDATE USING (
  organization_id = NULLIF(current_setting('app.organization_id', true), '')::uuid
) WITH CHECK (organization_id = NULLIF(current_setting('app.organization_id', true), '')::uuid);
CREATE POLICY organization_select ON organizations FOR SELECT USING (
  EXISTS (SELECT 1 FROM organization_memberships m WHERE m.organization_id = organizations.id
    AND m.user_id = NULLIF(current_setting('app.current_user_id', true), '')::uuid AND m.status <> 'REMOVED')
  OR EXISTS (SELECT 1 FROM organization_invitations i WHERE i.organization_id = organizations.id
    AND i.email = NULLIF(current_setting('app.current_email', true), '') AND i.status = 'PENDING' AND i.expires_at > now())
);
CREATE POLICY organization_insert ON organizations FOR INSERT WITH CHECK (
  created_by = NULLIF(current_setting('app.current_user_id', true), '')::uuid
);
CREATE POLICY organization_update ON organizations FOR UPDATE USING (
  id = NULLIF(current_setting('app.organization_id', true), '')::uuid
) WITH CHECK (id = NULLIF(current_setting('app.organization_id', true), '')::uuid);

GRANT SELECT, INSERT, UPDATE ON organizations, organization_memberships, organization_invitations, identity_tokens TO app_user;
REVOKE ALL ON platform_user_roles FROM app_user;
GRANT SELECT ON platform_user_roles TO app_user;
REVOKE ALL ON flyway_schema_history FROM app_user;
ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE SELECT, INSERT, UPDATE, DELETE ON TABLES FROM app_user;
