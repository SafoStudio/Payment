-- Four separate HTTP simulator profiles. Accounts, credentials, grants and routing remain explicit.
INSERT INTO providers(id,code,adapter_key,sandbox_only) VALUES
  ('10000000-0000-0000-0000-000000000011','ATLAS_CARD_MOCK','atlas-card-mock',true),
  ('10000000-0000-0000-0000-000000000012','RIVER_BANK_MOCK','river-bank-mock',true),
  ('10000000-0000-0000-0000-000000000013','ORBIT_WALLET_MOCK','orbit-wallet-mock',true),
  ('10000000-0000-0000-0000-000000000014','SUMMIT_PAY_MOCK','summit-pay-mock',true);
