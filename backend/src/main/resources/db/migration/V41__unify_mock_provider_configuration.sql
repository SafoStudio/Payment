-- Keep catalog IDs, credentials, scenarios, and operator-controlled statuses.
UPDATE providers
SET adapter_key = 'mock', updated_at = now()
WHERE adapter_key IN ('mock-card', 'mock-bank', 'mock-wallet');

INSERT INTO wallets (id, currency, status, balance)
VALUES
    ('00000000-0000-0000-0000-000000000003', 'EUR', 'ACTIVE', 0),
    ('00000000-0000-0000-0000-000000000004', 'EUR', 'ACTIVE', 0)
ON CONFLICT (id) DO NOTHING;

-- Add USD wallet support to the default mock. Keep existing route choices.
WITH added_capability AS (
    INSERT INTO provider_capabilities (provider_id, method, currency, min_amount, max_amount, enabled)
    SELECT id, 'WALLET', 'USD', 1.00, 5000.00, TRUE
    FROM providers
    WHERE code = 'mock-wallet' AND adapter_key = 'mock' AND type = 'WALLET'
    ON CONFLICT (provider_id, method, currency) DO NOTHING
    RETURNING provider_id
)
INSERT INTO routing_rules (method, currency, provider_id, priority, weight, enabled)
SELECT 'WALLET', 'USD', provider_id, 100, 100, TRUE
FROM added_capability
WHERE NOT EXISTS (SELECT 1 FROM routing_rules WHERE method = 'WALLET' AND currency = 'USD')
ON CONFLICT (method, currency, provider_id) DO NOTHING;
