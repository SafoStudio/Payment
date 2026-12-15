import { UiTextPipe } from '@core/localization/ui-text.pipe';
import {
  ChangeDetectionStrategy,
  Component,
  DestroyRef,
  inject,
  signal,
  effect,
} from '@angular/core';
import { FormsModule } from '@angular/forms';
import { OrganizationContext } from '@core/organization/organization-context';
import { StaleRequestError, type OrganizationScope } from '@core/graphql/request-lifetime';
import { OrganizationApi } from '@core/graphql/organization-api';
import {
  TenantProviderConnectionsDocument,
  RequestProviderConnectionDocument,
  RoutingRulesDocument,
  CreateRoutingRuleDocument,
  UpdateRoutingRuleDocument,
  DeleteRoutingRuleDocument,
  SaveRoutingDraftDocument,
  PublishRoutingDraftDocument,
  RollbackRoutingRevisionDocument,
  SimulateRoutingRevisionDocument,
  type SimulateRoutingRevisionQuery,
  type RoutingRuleEdit,
  PreviewRoutingDocument,
  PaymentRoutingDocument,
  RoutingMetricsDocument,
  ProviderConnectionCapabilitiesDocument,
  type PaymentRoutingQuery,
  type PreviewRoutingQuery,
  type ProviderConnectionCapabilitiesQuery,
  type RoutingMetricsQuery,
  type TenantProviderConnectionsQuery,
  type RoutingRulesQuery,
} from '@core/graphql/graphql';
import { toErrorMessage } from '@shared/utils/error';

@Component({
  selector: 'app-provider-connections',
  imports: [UiTextPipe, FormsModule],
  templateUrl: './connections.page.html',
  styleUrl: './providers-workspace.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ConnectionsPage {
  private readonly api = inject(OrganizationApi);
  private readonly context = inject(OrganizationContext);
  private readonly destroy = inject(DestroyRef);
  protected readonly revisions = signal<RoutingRulesQuery['routingRevisions']>([]);
  protected readonly simulation = signal<
    SimulateRoutingRevisionQuery['simulateRoutingRevision'] | null
  >(null);
  protected simulatedId = '';
  protected edits: RoutingRuleEdit[] = [];
  protected readonly data = signal<TenantProviderConnectionsQuery | null>(null);
  protected readonly rules = signal<RoutingRulesQuery['routingRules']>([]);
  protected readonly capabilities = signal<
    ProviderConnectionCapabilitiesQuery['providerConnectionCapabilities']
  >([]);
  protected capabilityBinding = '';
  protected readonly permissions = signal<string[]>([]);
  protected readonly error = signal('');
  protected readonly decision = signal<PreviewRoutingQuery['previewRouting'] | null>(null);
  protected readonly paymentRouting = signal<PaymentRoutingQuery['paymentRouting']>(null);
  protected readonly metrics = signal<RoutingMetricsQuery['routingMetrics'] | null>(null);
  protected readonly busy = signal(false);
  protected readonly organizationName = signal('');
  protected providerId = '';
  protected bindingId = '';
  protected method = 'CARD';
  protected currency = 'USD';
  protected amount = '10.00';
  protected priority = 10;
  protected paymentId = '';
  protected org = '';
  private generation = 0;

  constructor() {
    effect(() => {
      const scope = this.context.scope();
      const view = this.context.view();
      this.generation++;
      this.org = scope?.organizationId ?? '';
      this.data.set(null);
      this.rules.set([]);
      this.revisions.set([]);
      this.simulation.set(null);
      this.edits = [];
      this.capabilities.set([]);
      this.capabilityBinding = '';
      this.permissions.set([]);
      this.bindingId = '';
      this.providerId = '';
      this.method = 'CARD';
      this.currency = 'USD';
      this.amount = '10.00';
      this.priority = 10;
      this.error.set('');
      this.busy.set(false);
      this.decision.set(null);
      this.paymentId = '';
      this.paymentRouting.set(null);
      this.metrics.set(null);
      if (scope && view) void this.load();
    });
    this.destroy.onDestroy(() => {
      this.generation++;
    });
  }

  protected can(permission: string): boolean {
    return this.permissions().includes(permission);
  }

  protected async inspect(bindingId: string): Promise<void> {
    const generation = this.generation;
    const scope = this.scope();
    this.capabilityBinding = bindingId;
    this.capabilities.set([]);
    try {
      const data = await this.api.query(
        ProviderConnectionCapabilitiesDocument,
        { bindingId },
        scope,
      );
      if (
        generation === this.generation &&
        this.capabilityBinding === bindingId &&
        !this.destroy.destroyed &&
        this.context.isCurrent(scope)
      )
        this.capabilities.set(data.providerConnectionCapabilities);
    } catch (e) {
      if (this.context.handleFailure(scope, e)) return;
      if (
        generation === this.generation &&
        this.context.isCurrent(scope) &&
        this.capabilityBinding === bindingId
      )
        this.error.set(toErrorMessage(e, 'Unable to load capabilities'));
    }
  }

  protected async load(): Promise<void> {
    const generation = ++this.generation;
    const scope = this.scope();
    this.error.set('');
    this.busy.set(true);
    this.data.set(null);
    this.permissions.set([]);
    this.organizationName.set('');
    this.decision.set(null);
    this.rules.set([]);
    this.capabilities.set([]);
    this.capabilityBinding = '';
    try {
      const permissions = this.context.permissions();
      if (!permissions.includes('org:provider_connection:read'))
        throw new Error('Connection access denied');
      const [data, routes] = await Promise.all([
        this.api.query(TenantProviderConnectionsDocument, {}, scope),
        permissions.includes('org:routing:read')
          ? this.api.query(
              RoutingRulesDocument,
              { method: this.method, currency: this.currency },
              scope,
            )
          : Promise.resolve({ routingRules: [], routingRevisions: [] }),
      ]);
      if (
        generation !== this.generation ||
        this.destroy.destroyed ||
        !this.context.isCurrent(scope)
      )
        return;
      this.organizationName.set(this.context.view()?.organization.name ?? '');
      this.permissions.set(permissions);
      this.data.set(data);
      this.rules.set(routes.routingRules);
      this.revisions.set(routes.routingRevisions ?? []);
      this.edits = routes.routingRules.map(({ id, priority, enabled }) => ({
        id,
        priority,
        enabled,
      }));
      this.simulation.set(null);
    } catch (e) {
      if (this.context.handleFailure(scope, e)) return;
      if (generation === this.generation && this.context.isCurrent(scope))
        this.error.set(toErrorMessage(e, 'Unable to load connections'));
    } finally {
      if (
        generation === this.generation &&
        !this.destroy.destroyed &&
        this.context.isCurrent(scope)
      )
        this.busy.set(false);
    }
  }

  protected async request(): Promise<void> {
    await this.change((scope) =>
      this.api.mutate(RequestProviderConnectionDocument, { providerId: this.providerId }, scope),
    );
  }
  protected async createRule(): Promise<void> {
    await this.change((scope) =>
      this.api.mutate(
        CreateRoutingRuleDocument,
        {
          bindingId: this.bindingId,
          method: this.method,
          currency: this.currency,
          priority: this.priority,
        },
        scope,
      ),
    );
  }
  protected async toggle(rule: RoutingRulesQuery['routingRules'][number]): Promise<void> {
    await this.change((scope) =>
      this.api.mutate(
        UpdateRoutingRuleDocument,
        {
          id: rule.id,
          expectedVersion: rule.version,
          priority: rule.priority,
          enabled: !rule.enabled,
        },
        scope,
      ),
    );
  }
  protected async remove(rule: RoutingRulesQuery['routingRules'][number]): Promise<void> {
    await this.change((scope) =>
      this.api.mutate(
        DeleteRoutingRuleDocument,
        { id: rule.id, expectedVersion: rule.version },
        scope,
      ),
    );
  }
  protected async saveDraft(): Promise<void> {
    const edits = this.edits.filter((edit, index) => {
      const rule = this.rules()[index];
      return rule.priority !== edit.priority || rule.enabled !== edit.enabled;
    });
    await this.change((scope) => this.api.mutate(SaveRoutingDraftDocument, { edits }, scope));
  }

  protected async applyRevision(id: string, undo: boolean): Promise<void> {
    await this.change((scope) =>
      undo
        ? this.api.mutate(RollbackRoutingRevisionDocument, { id }, scope)
        : this.api.mutate(PublishRoutingDraftDocument, { id }, scope),
    );
  }

  protected async simulateRevision(id: string): Promise<void> {
    this.simulation.set(null);
    await this.readRouting('Unable to simulate routing', async (scope, isCurrent) => {
      const result = await this.api.query(SimulateRoutingRevisionDocument, { id }, scope);
      if (isCurrent()) {
        this.simulatedId = id;
        this.simulation.set(result.simulateRoutingRevision);
      }
    });
  }

  protected async preview(): Promise<void> {
    const generation = this.generation;
    const scope = this.scope();
    this.decision.set(null);
    this.error.set('');
    this.busy.set(true);
    try {
      const result = await this.api.query(
        PreviewRoutingDocument,
        { method: this.method, currency: this.currency, amount: this.amount },
        scope,
      );
      if (
        generation === this.generation &&
        !this.destroy.destroyed &&
        this.context.isCurrent(scope)
      ) {
        this.decision.set(result.previewRouting);
      }
    } catch (e) {
      if (this.context.handleFailure(scope, e)) return;
      if (generation === this.generation && this.context.isCurrent(scope))
        this.error.set(toErrorMessage(e, 'No eligible connection'));
    } finally {
      if (
        generation === this.generation &&
        !this.destroy.destroyed &&
        this.context.isCurrent(scope)
      )
        this.busy.set(false);
    }
  }

  protected async lookupPayment(): Promise<void> {
    const paymentId = this.paymentId.trim();
    this.paymentRouting.set(null);
    await this.readRouting('Unable to load the saved route', async (scope, isCurrent) => {
      const result = await this.api.query(PaymentRoutingDocument, { paymentId }, scope);
      if (!isCurrent() || this.paymentId.trim() !== paymentId) return;
      this.paymentRouting.set(result.paymentRouting ?? null);
      if (!result.paymentRouting) this.error.set('Payment route unavailable.');
    });
  }

  protected async loadMetrics(): Promise<void> {
    await this.readRouting('Unable to load routing metrics', async (scope, isCurrent) => {
      const result = await this.api.query(RoutingMetricsDocument, {}, scope);
      if (isCurrent()) this.metrics.set(result.routingMetrics);
    });
  }

  protected rate(count: number, total: number): string {
    return total ? `${((100 * count) / total).toFixed(1)}% (${count}/${total})` : '—';
  }

  private async readRouting(
    errorMessage: string,
    read: (scope: OrganizationScope, isCurrent: () => boolean) => Promise<void>,
  ): Promise<void> {
    if (this.busy()) return;
    const scope = this.scope();
    const generation = this.generation;
    const isCurrent = () =>
      generation === this.generation && !this.destroy.destroyed && this.context.isCurrent(scope);
    this.error.set('');
    this.busy.set(true);
    try {
      await read(scope, isCurrent);
    } catch (e) {
      if (this.context.handleFailure(scope, e)) return;
      if (isCurrent()) this.error.set(toErrorMessage(e, errorMessage));
    } finally {
      if (isCurrent()) this.busy.set(false);
    }
  }

  private async change(action: (scope: OrganizationScope) => Promise<unknown>): Promise<void> {
    if (this.busy()) return;
    const scope = this.scope();
    const generation = this.generation;
    this.busy.set(true);
    this.error.set('');
    try {
      await action(scope);
      if (
        generation === this.generation &&
        !this.destroy.destroyed &&
        this.context.isCurrent(scope)
      )
        await this.load();
    } catch (e) {
      if (this.context.handleFailure(scope, e)) return;
      if (generation === this.generation && this.context.isCurrent(scope))
        this.error.set(toErrorMessage(e, 'Change failed'));
    } finally {
      if (
        !this.destroy.destroyed &&
        generation === this.generation &&
        this.context.isCurrent(scope)
      )
        this.busy.set(false);
    }
  }
  private scope(): OrganizationScope {
    const scope = this.context.scope();
    if (!scope || scope.signal.aborted) throw new StaleRequestError();
    return scope;
  }
}
