-- Non-secret, deterministic foundation only. No identities, roles, funds or LIVE accounts.
INSERT INTO platform_entities(id,name) VALUES ('10000000-0000-0000-0000-000000000001','PSP Hub sandbox operator');
INSERT INTO providers(id,code,adapter_key,sandbox_only)
  VALUES ('10000000-0000-0000-0000-000000000002','MOCK','mock',true);
INSERT INTO provider_accounts(id,platform_entity_id,environment,provider_id,sandbox_only,region)
  VALUES ('10000000-0000-0000-0000-000000000003','10000000-0000-0000-0000-000000000001',
    'SANDBOX','10000000-0000-0000-0000-000000000002',true,'LOCAL');
INSERT INTO books(id,platform_entity_id,environment,currency) VALUES
  ('10000000-0000-0000-0000-000000000004','10000000-0000-0000-0000-000000000001','SANDBOX','USD'),
  ('10000000-0000-0000-0000-000000000005','10000000-0000-0000-0000-000000000001','SANDBOX','EUR');
