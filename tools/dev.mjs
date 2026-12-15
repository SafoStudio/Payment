import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { resolve } from 'node:path';

const root = fileURLToPath(new URL('../', import.meta.url));
const windows = process.platform === 'win32';
const maven = windows ? 'mvnw.cmd' : './mvnw';
const npm = windows ? 'npm.cmd' : 'npm';
const backend = (...args) => ({
  directory: 'backend',
  command: maven,
  args: ['-B', '--no-transfer-progress', ...args],
});
const client = (...args) => ({ directory: 'client', command: npm, args });
const mockProviders = (...args) => backend('-f', '../mock-providers/pom.xml', ...args);
const prettier = (mode) => ({
  directory: '.',
  command: process.execPath,
  args: ['client/node_modules/prettier/bin/prettier.cjs', mode, '.'],
});
const tasks = {
  setup: [client('ci')],
  api: [backend('spring-boot:run')],
  'mock:providers': [mockProviders('spring-boot:run')],
  'demo:routing': [
    mockProviders('-DskipTests', 'package'),
    backend(
      '-Dtest=MockProviderHubIT#simulatePublishAndRollbackRoutingOnHistoricalSales+lostResponseWorkerTakeoverAndRedeliveryProduceOneCapture',
      'test',
    ),
  ],
  'test:providers': [mockProviders('package')],
  web: [client('start')],
  'lint:api': [backend('checkstyle:check'), mockProviders('checkstyle:check')],
  'lint:web': [client('run', 'lint')],
  lint: ['lint:api', 'lint:web'],
  'fmt:api': [backend('spotless:apply'), mockProviders('spotless:apply')],
  'fmt:web': [client('run', 'format')],
  fmt: ['fmt:api', prettier('--write')],
  'fmt:check': [backend('spotless:check'), mockProviders('spotless:check'), prettier('--check')],
  'lint:fix': ['fmt:api', client('run', 'lint:fix'), prettier('--write'), 'lint'],
  build: [
    mockProviders('-DskipTests', 'clean', 'package'),
    backend('-DskipTests', 'clean', 'package'),
    client('run', 'build'),
  ],
  check: [prettier('--check'), 'build'],
  'test:access': [
    backend('-Dtest=ExecutionContextsTest,RlsConnectionTest,OrganizationAccessIT', 'clean', 'test'),
  ],
  'test:tenancy': [
    mockProviders('package'),
    backend(
      '-Dtest=BoundedRequestBodyFilterTest,BrowserRequestLimitsFilterTest,IdentityRequestLimiterTest,RecentPasskeyAuthenticationTest,LogoutControllerTest,SandboxDiagnosticsTest',
      'test',
    ),
    backend(
      '-Dtest=ModuleBoundariesTest,TreasuryIT,TreasuryHttpIT,SandboxDiagnosticsIT,ApiKeyTokenTest,ApiKeyFilterTest,WebhookSecurityTest,MerchantApiKeyIT,MerchantCommandIT,MerchantWebhookIT,ExecutionContextsTest,RlsConnectionTest,OrganizationAccessIT,FinancialIsolationIT,ProviderLifecycleIT,ProviderInboxIT,ProviderEventTest,ProviderEventRoutingIT,HttpMockProviderAdapterTest,MockWebhookVerifierTest,MockWebhookEndpointIT,MockProviderHubIT,CryptoServiceTest,MockProviderAdapterTest,ProviderAdapterRegistryTest,ProviderAttemptTest,AccountingProgressTest,PaymentRequestFingerprintTest,PaymentExecutionIT,RefundCapacityTest,RefundRequestIT,RefundExecutionIT,MoneyTest,FeeCalculatorTest,PostingTemplatesTest,JournalPostingIT,LedgerContractIT',
      'clean',
      'test',
    ),
  ],
};
const descriptions = {
  help: 'Show these commands',
  setup: 'Install frontend dependencies from the lockfile',
  api: 'Start the backend (requires configured PostgreSQL)',
  'mock:providers': 'Start the four local HTTP mock PSPs on port 18090',
  'demo:routing': 'Verify routing publication, rollback and worker crash recovery on payment_test',
  'test:providers': 'Run isolated mock PSP persistence, refund and delivery tests; no PostgreSQL',
  web: 'Start the Angular development server',
  lint: 'Check Java, TypeScript and Angular templates',
  'lint:api': 'Check Java with Checkstyle',
  'lint:web': 'Check TypeScript and Angular templates with ESLint',
  'lint:fix': 'Apply safe lint fixes and formatting, then check both apps',
  fmt: 'Format Java and supported project sources/configuration',
  'fmt:api': 'Format Java with Spotless',
  'fmt:web': 'Format frontend sources/configuration with Prettier',
  'fmt:check': 'Check formatting without changing source files',
  build: 'Build both apps; includes format/lint checks, skips backend tests',
  check: 'Check project formatting, lint and build both apps; no DB or tests',
  'test:access':
    'Run context and organization access tests (requires payment_test in local PostgreSQL)',
  'test:tenancy':
    'Run authorization, schema, repository and worker isolation tests (payment_test in local PostgreSQL)',
};

function run(task) {
  if (typeof task === 'string') {
    for (const step of tasks[task]) run(step);
    return;
  }
  console.log(`\n[${task.directory}] ${task.command} ${task.args.join(' ')}\n`);
  const options = { cwd: resolve(root, task.directory), stdio: 'inherit' };
  // Only fixed, internal npm/Maven arguments enter cmd; user input is never interpolated.
  const result =
    windows && task.command.endsWith('.cmd')
      ? spawnSync('cmd.exe', ['/d', '/s', '/c', [task.command, ...task.args].join(' ')], options)
      : spawnSync(task.command, task.args, options);
  if (result.error) {
    console.error(result.error.message);
    process.exit(1);
  }
  if (result.signal) {
    console.error(`Command interrupted: ${result.signal}`);
    process.exit(1);
  }
  if (result.status !== 0) process.exit(result.status ?? 1);
}

const command = process.argv[2] ?? 'help';
if (command === 'help') {
  for (const [name, description] of Object.entries(descriptions)) {
    console.log(`npm run ${name.padEnd(12)} ${description}`);
  }
} else if (Object.hasOwn(tasks, command)) {
  run(command);
} else {
  console.error(`Unknown command: ${command}. Run npm run help.`);
  process.exitCode = 1;
}
