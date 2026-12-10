import { UiTextPipe } from '@core/localization/ui-text.pipe';
import {
  ChangeDetectionStrategy,
  Component,
  DestroyRef,
  inject,
  signal,
  type OnInit,
} from '@angular/core';
import { FormsModule } from '@angular/forms';
import { AuthService } from '@core/auth/auth.service';
import { OrganizationApi } from '@core/graphql/organization-api';
import {
  PlatformProviderAccountsDocument,
  PlatformProviderOnboardingDocument,
  CreatePlatformProviderAccountDocument,
  UpdatePlatformProviderAccountDocument,
  PlatformProviderCapabilitiesDocument,
  SetPlatformProviderCapabilityDocument,
  BindProviderConnectionDocument,
  ReviewProviderBindingDocument,
  SetMerchantProviderCapabilityDocument,
  ProviderSecretMetadataDocument,
  RotateProviderSecretDocument,
  RevokeProviderSecretDocument,
  ReencryptProviderSecretsDocument,
  CreateProviderCatalogEntryDocument,
  PlatformMerchantProviderCapabilitiesDocument,
  type PlatformMerchantProviderCapabilitiesQuery,
  type PlatformProviderAccountsQuery,
  type PlatformProviderOnboardingQuery,
  type PlatformProviderCapabilitiesQuery,
  type ProviderSecretMetadataQuery,
} from '@core/graphql/graphql';
import { toErrorMessage } from '@shared/utils/error';

type Account = PlatformProviderAccountsQuery['platformProviderAccounts'][number];
type Binding = PlatformProviderOnboardingQuery['platformProviderBindings'][number];
type Secret = ProviderSecretMetadataQuery['providerSecretMetadata'][number];

@Component({
  selector: 'app-platform-providers',
  imports: [UiTextPipe, FormsModule],
  templateUrl: './platform-providers.page.html',
  styleUrl: './providers-workspace.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class PlatformProvidersPage implements OnInit {
  protected readonly auth = inject(AuthService);
  private readonly api = inject(OrganizationApi);
  private readonly destroy = inject(DestroyRef);
  protected readonly data = signal<PlatformProviderAccountsQuery | null>(null);
  protected readonly onboarding = signal<PlatformProviderOnboardingQuery | null>(null);
  protected readonly capabilities = signal<
    PlatformProviderCapabilitiesQuery['platformProviderCapabilities']
  >([]);
  protected readonly secrets = signal<Secret[]>([]);
  protected readonly selected = signal<Account | null>(null);
  protected readonly binding = signal<Binding | null>(null);
  protected readonly merchantCapabilities = signal<
    PlatformMerchantProviderCapabilitiesQuery['platformMerchantProviderCapabilities']
  >([]);
  protected readonly busy = signal(false);
  protected readonly error = signal('');
  protected providerId = '';
  protected region = 'LOCAL';
  protected catalogCode = '';
  protected catalogAdapter = 'mock';
  protected sandboxOnly = true;
  protected method = 'CARD';
  protected currency = 'USD';
  protected minAmount = '0.01';
  protected maxAmount = '1000.00';
  protected capSales = false;
  protected capRefunds = false;
  protected capStatus = true;
  protected verification = 'PENDING';
  protected merchantRef = '';
  protected holderRef = '';
  protected balanceRef = '';
  protected bindingSales = false;
  protected bindingRefunds = false;
  protected bindingStatus = true;
  protected secretName = 'api_key';
  protected secretValue = '';
  protected secretVersion = -1;
  private generation = 0;

  ngOnInit(): void {
    this.destroy.onDestroy(() => {
      this.generation++;
      this.secretValue = '';
    });
    void this.load();
  }

  protected async load(): Promise<void> {
    const generation = ++this.generation;
    this.busy.set(true);
    this.error.set('');
    this.secretValue = '';
    this.data.set(null);
    this.onboarding.set(null);
    this.capabilities.set([]);
    this.secrets.set([]);
    this.merchantCapabilities.set([]);
    try {
      const [data, onboarding] = await Promise.all([
        this.api.query(PlatformProviderAccountsDocument, {}),
        this.auth.hasPermission('platform:verification:review')
          ? this.api.query(PlatformProviderOnboardingDocument, {})
          : Promise.resolve(null),
      ]);
      if (generation !== this.generation || this.destroy.destroyed) return;
      this.data.set(data);
      this.onboarding.set(onboarding);
      const account = data.platformProviderAccounts.find((a) => a.id === this.selected()?.id);
      this.selected.set(account ?? null);
      if (account) await this.select(account);
      const binding = onboarding?.platformProviderBindings.find((b) => b.id === this.binding()?.id);
      this.chooseBinding(binding ?? null);
    } catch (e) {
      if (generation === this.generation)
        this.error.set(toErrorMessage(e, 'Unable to load platform accounts'));
    } finally {
      if (generation === this.generation && !this.destroy.destroyed) this.busy.set(false);
    }
  }

  protected async select(account: Account): Promise<void> {
    this.selected.set(account);
    this.capabilities.set([]);
    this.secrets.set([]);
    this.secretValue = '';
    this.secretVersion = -1;
    const generation = this.generation;
    try {
      const [caps, secrets] = await Promise.all([
        this.api.query(PlatformProviderCapabilitiesDocument, { accountId: account.id }),
        this.auth.hasPermission('platform:provider_secret:manage')
          ? this.api
              .query(ProviderSecretMetadataDocument, { accountId: account.id })
              .then((r) => r.providerSecretMetadata)
          : Promise.resolve([]),
      ]);
      if (
        generation !== this.generation ||
        this.selected()?.id !== account.id ||
        this.destroy.destroyed
      )
        return;
      this.capabilities.set(caps.platformProviderCapabilities);
      this.secrets.set(secrets);
    } catch (e) {
      if (generation === this.generation && this.selected()?.id === account.id)
        this.error.set(toErrorMessage(e, 'Unable to load account details'));
    }
  }

  protected chooseBinding(binding: Binding | null): void {
    this.binding.set(binding);
    this.verification = binding?.verificationStatus ?? 'PENDING';
    this.merchantRef = binding?.externalMerchantRef ?? '';
    this.holderRef = binding?.externalAccountHolderRef ?? '';
    this.balanceRef = binding?.externalBalanceRef ?? '';
    this.bindingSales = binding?.salesEnabled ?? false;
    this.bindingRefunds = binding?.refundsEnabled ?? false;
    this.bindingStatus = binding?.statusEnabled ?? true;
    this.merchantCapabilities.set([]);
    if (binding) void this.loadMerchantCapabilities(binding.id);
  }

  private async loadMerchantCapabilities(bindingId: string): Promise<void> {
    const generation = this.generation;
    try {
      const result = await this.api.query(PlatformMerchantProviderCapabilitiesDocument, {
        bindingId,
      });
      if (
        generation === this.generation &&
        this.binding()?.id === bindingId &&
        !this.destroy.destroyed
      )
        this.merchantCapabilities.set(result.platformMerchantProviderCapabilities);
    } catch (e) {
      if (generation === this.generation && this.binding()?.id === bindingId)
        this.error.set(toErrorMessage(e, 'Unable to load binding capabilities'));
    }
  }

  protected async createCatalog(): Promise<void> {
    await this.change(() =>
      this.api.mutate(CreateProviderCatalogEntryDocument, {
        code: this.catalogCode,
        adapterKey: this.catalogAdapter,
        sandboxOnly: this.sandboxOnly,
      }),
    );
  }
  protected async createAccount(): Promise<void> {
    await this.change(() =>
      this.api.mutate(CreatePlatformProviderAccountDocument, {
        providerId: this.providerId,
        region: this.region,
      }),
    );
  }
  protected async mode(account: Account, operation: 'sales' | 'refunds' | 'status'): Promise<void> {
    await this.change(() =>
      this.api.mutate(UpdatePlatformProviderAccountDocument, {
        input: {
          id: account.id,
          expectedVersion: account.version,
          status: account.status,
          salesEnabled: operation === 'sales' ? !account.salesEnabled : account.salesEnabled,
          refundsEnabled:
            operation === 'refunds' ? !account.refundsEnabled : account.refundsEnabled,
          statusEnabled: operation === 'status' ? !account.statusEnabled : account.statusEnabled,
        },
      }),
    );
  }
  protected async activate(account: Account): Promise<void> {
    await this.change(() =>
      this.api.mutate(UpdatePlatformProviderAccountDocument, {
        input: {
          id: account.id,
          expectedVersion: account.version,
          status: account.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE',
          salesEnabled: account.salesEnabled,
          refundsEnabled: account.refundsEnabled,
          statusEnabled: account.statusEnabled,
        },
      }),
    );
  }
  protected async capability(): Promise<void> {
    const account = this.selected();
    if (!account) return;
    await this.change(() =>
      this.api.mutate(SetPlatformProviderCapabilityDocument, {
        input: {
          accountId: account.id,
          expectedVersion: account.version,
          method: this.method,
          currency: this.currency,
          salesEnabled: this.capSales,
          refundsEnabled: this.capRefunds,
          statusEnabled: this.capStatus,
          minAmount: this.minAmount,
          maxAmount: this.maxAmount,
        },
      }),
    );
  }
  protected async bind(requestId: string): Promise<void> {
    const account = this.selected();
    if (account)
      await this.change(() =>
        this.api.mutate(BindProviderConnectionDocument, { requestId, accountId: account.id }),
      );
  }
  protected async review(): Promise<void> {
    const binding = this.binding();
    if (!binding) return;
    await this.change(() =>
      this.api.mutate(ReviewProviderBindingDocument, {
        input: {
          id: binding.id,
          expectedVersion: binding.version,
          verificationStatus: this.verification,
          externalMerchantRef: this.merchantRef || null,
          externalAccountHolderRef: this.holderRef || null,
          externalBalanceRef: this.balanceRef || null,
          salesEnabled: this.bindingSales,
          refundsEnabled: this.bindingRefunds,
          statusEnabled: this.bindingStatus,
        },
      }),
    );
  }
  protected async merchantCapability(): Promise<void> {
    const binding = this.binding();
    if (binding)
      await this.change(() =>
        this.api.mutate(SetMerchantProviderCapabilityDocument, {
          input: {
            bindingId: binding.id,
            expectedVersion: binding.version,
            method: this.method,
            currency: this.currency,
            salesEnabled: this.capSales,
            refundsEnabled: this.capRefunds,
            statusEnabled: this.capStatus,
          },
        }),
      );
  }
  protected async rotate(): Promise<void> {
    const account = this.selected();
    if (!account || this.busy()) return;
    const value = this.secretValue;
    this.secretValue = '';
    await this.change(() =>
      this.api.mutate(RotateProviderSecretDocument, {
        input: {
          accountId: account.id,
          name: this.secretName,
          value,
          expectedVersion: this.secretVersion,
        },
      }),
    );
  }
  protected async revoke(secret: Secret): Promise<void> {
    const account = this.selected();
    if (account)
      await this.change(() =>
        this.api.mutate(RevokeProviderSecretDocument, {
          accountId: account.id,
          name: secret.credentialKey,
          expectedVersion: secret.version,
        }),
      );
  }
  protected async reencrypt(): Promise<void> {
    const account = this.selected();
    if (account)
      await this.change(() =>
        this.api.mutate(ReencryptProviderSecretsDocument, { accountId: account.id }),
      );
  }
  private async change(action: () => Promise<unknown>): Promise<void> {
    if (this.busy()) return;
    this.busy.set(true);
    this.error.set('');
    try {
      await action();
      if (!this.destroy.destroyed) await this.load();
    } catch (e) {
      if (!this.destroy.destroyed) this.error.set(toErrorMessage(e, 'Change failed'));
    } finally {
      if (!this.destroy.destroyed) this.busy.set(false);
    }
  }
}
