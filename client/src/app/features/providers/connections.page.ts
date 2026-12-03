import {
  ChangeDetectionStrategy,
  Component,
  DestroyRef,
  inject,
  signal,
  type OnInit,
} from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute } from '@angular/router';
import { OrganizationApi } from '@core/graphql/organization-api';
import {
  CurrentOrganizationDocument,
  TenantProviderConnectionsDocument,
  RequestProviderConnectionDocument,
  RoutingRulesDocument,
  CreateRoutingRuleDocument,
  UpdateRoutingRuleDocument,
  DeleteRoutingRuleDocument,
  PreviewRoutingDocument,
  ProviderConnectionCapabilitiesDocument,
  type ProviderConnectionCapabilitiesQuery,
  type TenantProviderConnectionsQuery,
  type RoutingRulesQuery,
} from '@core/graphql/graphql';
import { toErrorMessage } from '@shared/utils/error';

@Component({
  selector: 'app-provider-connections',
  imports: [FormsModule],
  templateUrl: './connections.page.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ConnectionsPage implements OnInit {
  private readonly api = inject(OrganizationApi);
  private readonly route = inject(ActivatedRoute);
  private readonly destroy = inject(DestroyRef);
  protected readonly data = signal<TenantProviderConnectionsQuery | null>(null);
  protected readonly rules = signal<RoutingRulesQuery['routingRules']>([]);
  protected readonly capabilities = signal<
    ProviderConnectionCapabilitiesQuery['providerConnectionCapabilities']
  >([]);
  protected capabilityBinding = '';
  protected readonly permissions = signal<string[]>([]);
  protected readonly error = signal('');
  protected readonly decision = signal('');
  protected readonly busy = signal(false);
  protected readonly organizationName = signal('');
  protected providerId = '';
  protected bindingId = '';
  protected method = 'CARD';
  protected currency = 'USD';
  protected amount = '10.00';
  protected priority = 10;
  protected org = '';
  private generation = 0;

  ngOnInit(): void {
    const subscription = this.route.paramMap.subscribe((params) => {
      this.org = params.get('organizationId') ?? '';
      this.data.set(null);
      this.rules.set([]);
      this.capabilities.set([]);
      this.capabilityBinding = '';
      this.permissions.set([]);
      this.bindingId = '';
      this.providerId = '';
      this.decision.set('');
      void this.load();
    });
    this.destroy.onDestroy(() => {
      this.generation++;
      subscription.unsubscribe();
    });
  }

  protected can(permission: string): boolean {
    return this.permissions().includes(permission);
  }

  protected async inspect(bindingId: string): Promise<void> {
    const generation = this.generation;
    this.capabilityBinding = bindingId;
    this.capabilities.set([]);
    try {
      const data = await this.api.query(
        ProviderConnectionCapabilitiesDocument,
        { bindingId },
        this.org,
      );
      if (
        generation === this.generation &&
        this.capabilityBinding === bindingId &&
        !this.destroy.destroyed
      )
        this.capabilities.set(data.providerConnectionCapabilities);
    } catch (e) {
      if (generation === this.generation && this.capabilityBinding === bindingId)
        this.error.set(toErrorMessage(e, 'Unable to load capabilities'));
    }
  }

  protected async load(): Promise<void> {
    const generation = ++this.generation;
    const org = this.org;
    this.error.set('');
    this.busy.set(true);
    this.data.set(null);
    this.permissions.set([]);
    this.organizationName.set('');
    this.decision.set('');
    this.rules.set([]);
    this.capabilities.set([]);
    this.capabilityBinding = '';
    try {
      const current = await this.api.query(CurrentOrganizationDocument, {}, org);
      const permissions = current.currentOrganization.permissions;
      if (!permissions.includes('org:provider_connection:read'))
        throw new Error('Connection access denied');
      const [data, routes] = await Promise.all([
        this.api.query(TenantProviderConnectionsDocument, {}, org),
        permissions.includes('org:routing:read')
          ? this.api
              .query(RoutingRulesDocument, { method: this.method, currency: this.currency }, org)
              .then((r) => r.routingRules)
          : Promise.resolve([]),
      ]);
      if (generation !== this.generation || this.destroy.destroyed) return;
      this.organizationName.set(current.currentOrganization.organization.name);
      this.permissions.set(permissions);
      this.data.set(data);
      this.rules.set(routes);
    } catch (e) {
      if (generation === this.generation)
        this.error.set(toErrorMessage(e, 'Unable to load connections'));
    } finally {
      if (generation === this.generation && !this.destroy.destroyed) this.busy.set(false);
    }
  }

  protected async request(): Promise<void> {
    await this.change(() =>
      this.api.mutate(RequestProviderConnectionDocument, { providerId: this.providerId }, this.org),
    );
  }
  protected async createRule(): Promise<void> {
    await this.change(() =>
      this.api.mutate(
        CreateRoutingRuleDocument,
        {
          bindingId: this.bindingId,
          method: this.method,
          currency: this.currency,
          priority: this.priority,
        },
        this.org,
      ),
    );
  }
  protected async toggle(rule: RoutingRulesQuery['routingRules'][number]): Promise<void> {
    await this.change(() =>
      this.api.mutate(
        UpdateRoutingRuleDocument,
        {
          id: rule.id,
          expectedVersion: rule.version,
          priority: rule.priority,
          enabled: !rule.enabled,
        },
        this.org,
      ),
    );
  }
  protected async remove(rule: RoutingRulesQuery['routingRules'][number]): Promise<void> {
    await this.change(() =>
      this.api.mutate(
        DeleteRoutingRuleDocument,
        { id: rule.id, expectedVersion: rule.version },
        this.org,
      ),
    );
  }
  protected async preview(): Promise<void> {
    const generation = this.generation;
    this.decision.set('');
    this.error.set('');
    this.busy.set(true);
    try {
      const result = await this.api.query(
        PreviewRoutingDocument,
        { method: this.method, currency: this.currency, amount: this.amount },
        this.org,
      );
      if (generation === this.generation && !this.destroy.destroyed)
        this.decision.set(`Selected connection: ${result.previewRouting.bindingId}`);
    } catch (e) {
      if (generation === this.generation)
        this.error.set(toErrorMessage(e, 'No eligible connection'));
    } finally {
      if (generation === this.generation && !this.destroy.destroyed) this.busy.set(false);
    }
  }
  private async change(action: () => Promise<unknown>): Promise<void> {
    if (this.busy()) return;
    const generation = this.generation;
    this.busy.set(true);
    this.error.set('');
    try {
      await action();
      if (generation === this.generation && !this.destroy.destroyed) await this.load();
    } catch (e) {
      if (generation === this.generation) this.error.set(toErrorMessage(e, 'Change failed'));
    } finally {
      if (!this.destroy.destroyed && generation === this.generation) this.busy.set(false);
    }
  }
}
