import { UiTextPipe } from '@core/localization/ui-text.pipe';
import {
  ChangeDetectionStrategy,
  Component,
  DestroyRef,
  effect,
  inject,
  signal,
} from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute } from '@angular/router';
import { OrganizationContext } from '@core/organization/organization-context';
import { OrganizationApi } from '@core/graphql/organization-api';
import {
  OrganizationAccountsDocument,
  OrganizationBalancesDocument,
  OrganizationStatementDocument,
  OrganizationFeeAgreementsDocument,
  OrganizationAuditDocument,
  OrganizationNotificationsDocument,
  MarkOrganizationNotificationReadDocument,
  type OrganizationAccountsQuery,
  type OrganizationBalancesQuery,
  type OrganizationStatementQuery,
  type OrganizationFeeAgreementsQuery,
  type OrganizationAuditQuery,
  type OrganizationNotificationsQuery,
} from '@core/graphql/graphql';
import type { OrganizationScope } from '@core/graphql/request-lifetime';
import { formatAmount } from '@shared/utils/money';

type Audit = OrganizationAuditQuery['organizationAudit'];
type Notifications = OrganizationNotificationsQuery['organizationNotifications'];
@Component({
  selector: 'app-organization-records',
  imports: [UiTextPipe, FormsModule],
  templateUrl: './organization-records.page.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
  styles: ':host { display:block; min-inline-size:0; overflow-wrap:anywhere; }',
})
export class OrganizationRecordsPage {
  protected readonly formatAmount = formatAmount;
  protected readonly context = inject(OrganizationContext);
  private readonly api = inject(OrganizationApi);
  private readonly route = inject(ActivatedRoute);
  private readonly destroy = inject(DestroyRef);
  protected readonly kind = this.route.snapshot.data['kind'] as
    'accounts' | 'fees' | 'audit' | 'notifications';
  protected readonly accounts = signal<OrganizationAccountsQuery['organizationAccounts']>([]);
  protected readonly balances = signal<OrganizationBalancesQuery['organizationBalances']>([]);
  protected readonly statement = signal<
    OrganizationStatementQuery['organizationStatement']['items']
  >([]);
  protected readonly fees = signal<OrganizationFeeAgreementsQuery['organizationFeeAgreements']>([]);
  protected readonly audit = signal<Audit['items']>([]);
  protected readonly notifications = signal<Notifications['items']>([]);
  protected readonly busy = signal(false);
  protected readonly error = signal('');
  protected readonly hasMore = signal(false);
  protected currency = 'USD';
  private cursor: string | null = null;
  private generation = 0;
  constructor() {
    effect(() => {
      const scope = this.context.scope();
      const view = this.context.view();
      this.generation++;
      this.reset();
      this.currency = 'USD';
      if (scope && view) void this.load(false);
    });
    this.destroy.onDestroy(() => this.generation++);
  }
  private reset(): void {
    this.accounts.set([]);
    this.balances.set([]);
    this.statement.set([]);
    this.fees.set([]);
    this.audit.set([]);
    this.notifications.set([]);
    this.cursor = null;
    this.hasMore.set(false);
    this.error.set('');
    this.busy.set(false);
  }
  protected async load(more: boolean): Promise<void> {
    const scope = this.context.scope();
    if (!scope || (more && this.busy())) return;
    const generation = more ? this.generation : ++this.generation;
    if (!more) this.reset();
    const after = more ? this.cursor : null;
    this.busy.set(true);
    this.error.set('');
    try {
      switch (this.kind) {
        case 'accounts': {
          const [metadata, balances, { organizationStatement: page }] = await Promise.all([
            more ? Promise.resolve(null) : this.api.query(OrganizationAccountsDocument, {}, scope),
            more ? Promise.resolve(null) : this.api.query(OrganizationBalancesDocument, {}, scope),
            this.api.query(
              OrganizationStatementDocument,
              { currency: this.currency, after },
              scope,
            ),
          ]);
          if (!this.current(scope, generation)) return;
          if (metadata) this.accounts.set(metadata.organizationAccounts);
          if (balances) this.balances.set(balances.organizationBalances);
          this.statement.update((rows) => (more ? [...rows, ...page.items] : page.items));
          this.cursor = page.nextCursor ?? null;
          this.hasMore.set(page.hasMore);
          break;
        }
        case 'fees': {
          const data = await this.api.query(
            OrganizationFeeAgreementsDocument,
            { currency: this.currency },
            scope,
          );
          if (this.current(scope, generation)) this.fees.set(data.organizationFeeAgreements);
          break;
        }
        case 'audit': {
          const { organizationAudit: page } = await this.api.query(
            OrganizationAuditDocument,
            { after },
            scope,
          );
          if (!this.current(scope, generation)) return;
          this.audit.update((rows) => (more ? [...rows, ...page.items] : page.items));
          this.cursor = page.nextCursor ?? null;
          this.hasMore.set(page.hasMore);
          break;
        }
        case 'notifications': {
          const { organizationNotifications: page } = await this.api.query(
            OrganizationNotificationsDocument,
            { after },
            scope,
          );
          if (!this.current(scope, generation)) return;
          this.notifications.update((rows) => (more ? [...rows, ...page.items] : page.items));
          this.cursor = page.nextCursor ?? null;
          this.hasMore.set(page.hasMore);
          break;
        }
      }
    } catch (error) {
      if (this.current(scope, generation) && !this.context.handleFailure(scope, error))
        this.error.set(error instanceof Error ? error.message : 'Unable to load records');
    } finally {
      if (this.current(scope, generation)) this.busy.set(false);
    }
  }
  protected async markRead(id: string): Promise<void> {
    const scope = this.context.scope();
    const generation = this.generation;
    if (!scope || this.busy()) return;
    this.busy.set(true);
    try {
      const result = await this.api.mutate(MarkOrganizationNotificationReadDocument, { id }, scope);
      if (this.current(scope, generation) && result.markOrganizationNotificationRead.found) {
        const readAt = result.markOrganizationNotificationRead.readAt;
        this.notifications.update((rows) =>
          rows.map((row) => row.id === id ? { ...row, readAt } : row),
        );
      }
    } catch (error) {
      if (this.current(scope, generation) && !this.context.handleFailure(scope, error))
        this.error.set(error instanceof Error ? error.message : 'Unable to mark notification read');
    } finally {
      if (this.current(scope, generation)) this.busy.set(false);
    }
  }
  private current(scope: OrganizationScope, generation: number): boolean {
    return (
      !this.destroy.destroyed && this.generation === generation && this.context.isCurrent(scope)
    );
  }
}
