import { createServer } from 'node:http';
import { createHash, createHmac, randomUUID, timingSafeEqual } from 'node:crypto';
import { mkdir, open, readFile, rename } from 'node:fs/promises';
import { resolve } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';

const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const options = new Set(process.argv.slice(2));
if ([...options].some((value) => !['--listen', '--pay'].includes(value)) || options.size > 1)
  throw new Error('Use no arguments, --listen, or --pay');
const listen = !options.has('--pay');
const pay = !options.has('--listen');
const key = process.env.MERCHANT_API_KEY;
const secret = process.env.MERCHANT_WEBHOOK_SECRET;
const signingVersion = process.env.MERCHANT_WEBHOOK_KEY_ID ?? '1';
const previousSecret = process.env.MERCHANT_WEBHOOK_PREVIOUS_SECRET;
const previousVersion = process.env.MERCHANT_WEBHOOK_PREVIOUS_KEY_ID;
const organization = process.env.MERCHANT_ORGANIZATION_ID?.toLowerCase();
const port = Number(process.env.MERCHANT_DEMO_PORT ?? 18092);
const verifiedPayments = new Set();
let server;

function oneHeader(request, name) {
  if (
    request.rawHeaders.filter(
      (value, index) => index % 2 === 0 && value.toLowerCase() === name.toLowerCase(),
    ).length !== 1
  )
    throw new Error('Invalid webhook headers');
  return request.headers[name.toLowerCase()];
}

async function receiver() {
  if (
    !secret ||
    !uuid.test(organization ?? '') ||
    !Number.isInteger(port) ||
    port < 1 ||
    port > 65535
  )
    throw new Error('Set MERCHANT_WEBHOOK_SECRET, MERCHANT_ORGANIZATION_ID and a valid demo port');
  if (
    !/^[1-9][0-9]{0,8}$/.test(signingVersion) ||
    (previousSecret &&
      (!/^[1-9][0-9]{0,8}$/.test(previousVersion ?? '') || previousVersion === signingVersion))
  )
    throw new Error('Set distinct positive signing key IDs for current/previous secrets');
  const signingKeys = new Map([
    [signingVersion, secret],
    ...(previousSecret ? [[previousVersion, previousSecret]] : []),
  ]);
  const directory = resolve('target/merchant-demo');
  await mkdir(directory, { recursive: true });
  const path = resolve(directory, `${organization}-${port}.json`);
  let processed = new Map();
  try {
    const stored = JSON.parse(await readFile(path, 'utf8'));
    if (
      !Array.isArray(stored) ||
      stored.length > 5000 ||
      stored.some(
        (value) =>
          !Array.isArray(value) ||
          value.length !== 2 ||
          typeof value[0] !== 'string' ||
          typeof value[1] !== 'string' ||
          !uuid.test(value[0]) ||
          !uuid.test(value[1]),
      )
    )
      throw new Error('Invalid receiver event state');
    processed = new Map(stored);
    for (const paymentId of processed.values()) verifiedPayments.add(paymentId);
  } catch (error) {
    if (error.code !== 'ENOENT')
      throw new Error('Receiver state unavailable; refusing to forget deduplication');
  }
  let writes = Promise.resolve();
  server = createServer(
    { requestTimeout: 15000, headersTimeout: 5000, maxHeaderSize: 8192 },
    async (request, response) => {
      try {
        if (request.method !== 'POST' || request.url !== '/events') {
          response.writeHead(404).end();
          return;
        }
        const chunks = [];
        let size = 0;
        for await (const chunk of request) {
          size += chunk.length;
          if (size > 65536) {
            response.writeHead(413).end();
            return;
          }
          chunks.push(chunk);
        }
        const body = Buffer.concat(chunks);
        const timestamp = oneHeader(request, 'Webhook-Timestamp');
        const signature = oneHeader(request, 'Webhook-Signature');
        const selectedSecret = signingKeys.get(oneHeader(request, 'Webhook-Key-Id'));
        const endpoint = oneHeader(request, 'Webhook-Endpoint-Id');
        if (!selectedSecret || !uuid.test(endpoint ?? '')) {
          response.writeHead(401).end();
          return;
        }
        if (
          !/^[0-9]{1,12}$/.test(timestamp ?? '') ||
          Math.abs(Math.floor(Date.now() / 1000) - Number(timestamp)) > 300 ||
          !/^v1=[0-9a-f]{64}$/.test(signature ?? '')
        ) {
          response.writeHead(401).end();
          return;
        }
        const expected = createHmac('sha256', selectedSecret)
          .update(`${timestamp}.`, 'ascii')
          .update(body)
          .digest();
        if (!timingSafeEqual(expected, Buffer.from(signature.slice(3), 'hex'))) {
          response.writeHead(401).end();
          return;
        }
        const event = JSON.parse(body.toString('utf8'));
        if (
          !uuid.test(event.id ?? '') ||
          !uuid.test(event.data?.paymentId ?? '') ||
          event.id !== oneHeader(request, 'Webhook-Id') ||
          event.schemaVersion !== 1 ||
          event.organizationId !== organization ||
          event.environment !== 'SANDBOX'
        ) {
          response.writeHead(400).end();
          return;
        }
        const duplicate = await (writes = writes.then(async () => {
          if (processed.has(event.id)) return true;
          if (processed.size >= 5000) throw new Error('Receiver demo event capacity reached');
          const next = new Map([...processed, [event.id, event.data.paymentId]]);
          const temporary = `${path}.${process.pid}.tmp`;
          const file = await open(temporary, 'w');
          try {
            await file.writeFile(JSON.stringify([...next]));
            await file.sync();
          } finally {
            await file.close();
          }
          await rename(temporary, path);
          processed = next;
          return false;
        }));
        verifiedPayments.add(event.data.paymentId);
        console.log(
          `Verified ${event.type}: event ${event.id}${duplicate ? ' (duplicate; business action skipped)' : ' (stored once)'}`,
        );
        response
          .writeHead(200, { 'Content-Type': 'application/json' })
          .end(JSON.stringify({ accepted: true, duplicate }));
      } catch {
        response.writeHead(503).end();
      }
    },
  );
  server.maxHeadersCount = 32;
  await new Promise((done, reject) => {
    server.once('error', reject);
    server.listen(port, '127.0.0.1', done);
  });
  console.log(`Merchant demo receiver: http://127.0.0.1:${port}/events (SANDBOX only)`);
}

async function payment() {
  if (!key || !uuid.test(organization ?? ''))
    throw new Error(
      'Set MERCHANT_API_KEY with payment read/create scopes and MERCHANT_ORGANIZATION_ID',
    );
  const base = new URL(process.env.MERCHANT_API_BASE_URL ?? 'http://127.0.0.1:8080');
  if (
    base.protocol !== 'http:' ||
    !['127.0.0.1', 'localhost'].includes(base.hostname) ||
    base.username ||
    base.password ||
    base.search ||
    base.hash ||
    base.pathname !== '/'
  )
    throw new Error('The merchant demo accepts a loopback HTTP hub origin only');
  const binding = process.env.MERCHANT_PAYMENT_BINDING_ID?.toLowerCase();
  if (binding && !uuid.test(binding)) throw new Error('Invalid merchant binding UUID');
  const requestedReference = process.env.MERCHANT_DEMO_REFERENCE;
  if (requestedReference && !/^[A-Za-z0-9._:-]{1,200}$/.test(requestedReference))
    throw new Error('Invalid merchant demo reference');
  const directory = resolve('target/merchant-demo');
  await mkdir(directory, { recursive: true });
  const suffix = requestedReference
    ? createHash('sha256').update(requestedReference).digest('hex').slice(0, 32)
    : 'default';
  const intentPath = resolve(directory, `client-${organization}-${suffix}.json`);
  let intent;
  try {
    const file = await open(intentPath, 'wx');
    try {
      intent = {
        reference: requestedReference ?? `merchant-demo-${randomUUID()}`,
        bindingId: binding ?? null,
      };
      await file.writeFile(JSON.stringify(intent));
      await file.sync();
    } finally {
      await file.close();
    }
  } catch (error) {
    if (error.code !== 'EEXIST')
      throw new Error('Cannot persist the client command before submitting it');
    // An atomic create chooses one command even when two demo clients start together.
    for (let attempt = 0; attempt < 20; attempt++) {
      try {
        intent = JSON.parse(await readFile(intentPath, 'utf8'));
        break;
      } catch {
        await delay(100);
      }
    }
  }
  if (
    !intent ||
    typeof intent.reference !== 'string' ||
    !/^[A-Za-z0-9._:-]{1,200}$/.test(intent.reference) ||
    intent.bindingId !== (binding ?? null) ||
    (requestedReference && intent.reference !== requestedReference)
  )
    throw new Error(
      'Stored demo command differs from the selected binding/reference; restore its configuration to resume, or explicitly choose a new MERCHANT_DEMO_REFERENCE',
    );
  const reference = intent.reference;
  const command = {
    amount: '1.00',
    currency: 'USD',
    method: 'CARD',
    merchantReference: reference,
    ...(binding ? { bindingId: binding } : {}),
  };
  async function call(path, body) {
    const response = await fetch(new URL(`/api/v1${path}`, base), {
      method: body ? 'POST' : 'GET',
      redirect: 'error',
      signal: AbortSignal.timeout(10000),
      headers: {
        Authorization: `Bearer ${key}`,
        ...(body ? { 'Content-Type': 'application/json', 'Idempotency-Key': reference } : {}),
      },
      ...(body ? { body: JSON.stringify(body) } : {}),
    });
    return { status: response.status, body: await response.json() };
  }
  const first = await call('/payments', command);
  if (first.status !== 202 || !uuid.test(first.body.id ?? ''))
    throw new Error(
      `Payment not accepted: HTTP ${first.status}, ${first.body.code ?? 'invalid response'}`,
    );
  const replay = await call('/payments', command);
  if (replay.status !== 202 || replay.body.id !== first.body.id)
    throw new Error('Idempotent payment replay failed');
  const conflict = await call('/payments', { ...command, amount: '1.01' });
  if (conflict.status !== 409)
    throw new Error('Changed payment did not produce an idempotency conflict');
  console.log(
    `Payment ${first.body.id}: identical retry returned the same ID; changed amount rejected`,
  );
  const deadline = Date.now() + 60000;
  let completed = false;
  while (Date.now() < deadline) {
    const status = await call(`/payments/${first.body.id}`);
    if (status.status !== 200) throw new Error(`Status unavailable: HTTP ${status.status}`);
    if (status.body.status === 'SUCCEEDED' && status.body.accountingStatus === 'POSTED') {
      completed = true;
      break;
    }
    if (['FAILED', 'CANCELLED'].includes(status.body.status))
      throw new Error(`Payment finished as ${status.body.status}`);
    await delay(1000);
  }
  if (!completed)
    throw new Error(
      'Payment did not complete; inspect the scoped worker, provider and customer-action status',
    );
  if (listen) {
    const until = Date.now() + 60000;
    while (!verifiedPayments.has(first.body.id) && Date.now() < until) await delay(250);
    if (!verifiedPayments.has(first.body.id))
      throw new Error(
        'Signed payment event not received; inspect the endpoint and delivery worker',
      );
  }
  console.log(
    `Payment ${first.body.id}: SUCCEEDED / POSTED${listen ? '; signed callback verified and deduplicated' : ''}`,
  );
}

try {
  if (listen) await receiver();
  if (pay) await payment();
  if (options.has('--listen')) {
    console.log('Use workspace replay to observe duplicate event deduplication. Stop with Ctrl+C.');
    await new Promise((done) => {
      process.once('SIGINT', done);
      process.once('SIGTERM', done);
    });
  }
} catch (error) {
  console.error(error.message);
  process.exitCode = 1;
} finally {
  if (server?.listening) await new Promise((done) => server.close(done));
}
