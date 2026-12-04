import { randomBytes, randomUUID } from 'node:crypto';
import { mkdir, writeFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import { resolve } from 'node:path';

const root = fileURLToPath(new URL('../', import.meta.url));
const base = process.env.MOCK_PSP_URL ?? 'http://127.0.0.1:18090';
const origin = new URL(base);
if (origin.protocol !== 'http:' || !['127.0.0.1', 'localhost', '[::1]'].includes(origin.hostname)) {
  throw new Error('The demo requires the local mock-providers service');
}
const admin = process.env.MOCK_PSP_ADMIN_KEY ?? 'demo-admin-local-only';
const profiles = [
  ['atlas-card', 'CARD'],
  ['river-bank', 'BANK_TRANSFER'],
  ['orbit-wallet', 'WALLET'],
  ['summit-pay', 'CARD'],
];
const credentials = [];
const receipts = [];
async function call(path, method = 'GET', body, headers = {}) {
  const response = await fetch(new URL(path, base), {
    method,
    redirect: 'error',
    signal: AbortSignal.timeout(10_000),
    headers: { 'Content-Type': 'application/json', ...headers },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  if (!response.ok) throw new Error(`Mock service returned HTTP ${response.status} for ${path}`);
  return response.json();
}

await call('/health');
for (const [provider, method] of profiles) {
  const accountId = randomUUID();
  const apiKey = randomBytes(24).toString('hex');
  const webhookSecret = randomBytes(32).toString('hex');
  // No hub identity, grant, account, ledger balance or routing rule is created by this script.
  await call(
    `/admin/${provider}/accounts`,
    'POST',
    { accountId, apiKey, webhookSecret, webhookUrl: null },
    { 'X-Mock-Admin-Key': admin },
  );
  credentials.push({ provider, adapter: `${provider}-mock`, accountId, apiKey, webhookSecret });
  const headers = { 'X-Mock-Account': accountId, 'X-Mock-Key': apiKey };
  const submit = (kind, amount, originalReference, scenario = 'SUCCESS') =>
    call(
      `/v1/${provider}/operations`,
      'POST',
      {
        operationId: randomUUID(),
        kind,
        amount,
        currency: 'USD',
        method,
        originalReference,
        metadata: { bindingId: 'demo-merchant' },
        scenario,
      },
      headers,
    );
  const sale = await submit('SALE', '100', null);
  const refunds = [];
  for (const amount of ['10', '20', '70'])
    refunds.push(await submit('REFUND', amount, sale.reference));
  const hosted = await submit('SALE', '5', null, 'CUSTOMER_ACTION');
  receipts.push({ provider, accountId, sale, refunds, checkout: hosted });
  console.log(`${provider}: SALE 100 USD → refunds 10 + 20 + 70 USD; checkout ${hosted.actionUrl}`);
}
const destination = resolve(root, 'target/mock-providers-demo');
await mkdir(destination, { recursive: true });
await writeFile(
  resolve(destination, 'accounts.json'),
  JSON.stringify(credentials, null, 2) + '\n',
  { mode: 0o600 },
);
await writeFile(resolve(destination, 'receipts.json'), JSON.stringify(receipts, null, 2) + '\n');
console.log(
  'Fictitious demo account credentials and receipts saved under target/mock-providers-demo/.',
);
