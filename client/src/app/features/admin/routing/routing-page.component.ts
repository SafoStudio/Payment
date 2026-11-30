import {
  ChangeDetectionStrategy,
  Component,
  computed,
  inject,
  signal,
  type OnInit,
} from '@angular/core';
import { CursorList } from '@core/graphql/cursor-list';
import { RouterLink } from '@angular/router';
import { AuthService } from '@core/auth/auth.service';
import { toAppError } from '@core/graphql/error-handler';
import type { PaymentMethod } from '@core/graphql/graphql';
import { formatDate } from '@shared/utils/date';
import { paymentMethods, routingApi, type RoutingRuleRow } from './routing.api';
import { RoutingResolverComponent } from './routing-resolver.component';
import { RoutingRuleFormComponent } from './routing-rule-form.component';

type EnabledFilter = '' | 'true' | 'false';

@Component({
  selector: 'app-routing-page',
  imports: [RouterLink, RoutingResolverComponent, RoutingRuleFormComponent],
  templateUrl: './routing-page.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class RoutingPageComponent implements OnInit {
  private readonly auth = inject(AuthService);
  private readonly pageSize = 20;
  protected readonly page = new CursorList((after) => this.fetchPage(after));

  protected readonly method = signal<PaymentMethod | ''>('');
  protected readonly currency = signal('');
  protected readonly enabled = signal<EnabledFilter>('');
  protected readonly createOpen = signal(false);
  protected readonly editingRules = signal<readonly RoutingRuleRow[]>([]);
  protected readonly resolveOpen = signal(false);
  protected readonly actionBusyId = signal<string | null>(null);
  protected readonly actionError = signal<string | null>(null);
  protected readonly canManage = computed(() => this.auth.hasPermission('routing:manage:all'));
  protected readonly methodOptions = [{ value: '', label: 'All methods' }, ...paymentMethods];
  protected readonly enabledOptions = [
    { value: '', label: 'All' },
    { value: 'true', label: 'Enabled' },
    { value: 'false', label: 'Disabled' },
  ];
  protected readonly formatDate = formatDate;

  ngOnInit(): void {
    void this.page.reload();
  }

  protected onMethodChange(value: string): void {
    this.method.set(value as PaymentMethod | '');
    void this.page.reload();
  }

  protected onCurrencyChange(value: string): void {
    this.currency.set(value.trim().toUpperCase());
    void this.page.reload();
  }

  protected onEnabledChange(value: string): void {
    this.enabled.set(value as EnabledFilter);
    void this.page.reload();
  }

  protected enabledClass(enabled: boolean): string {
    return enabled ? 'status--active' : 'status--disabled';
  }

  protected toggleCreate(): void {
    this.editingRules.set([]);
    this.createOpen.update((open) => !open);
  }

  protected openEdit(rule: RoutingRuleRow): void {
    this.createOpen.set(false);
    this.editingRules.set([rule]);
  }

  protected closeForm(): void {
    this.createOpen.set(false);
    this.editingRules.set([]);
  }

  protected formSaved(): void {
    this.closeForm();
    void this.page.reload();
  }

  protected async toggleEnabled(rule: RoutingRuleRow): Promise<void> {
    await this.runAction(rule.id, () => routingApi.setEnabled(rule.id, !rule.enabled));
  }

  protected async delete(rule: RoutingRuleRow): Promise<void> {
    if (this.actionBusyId() || !confirm(`Delete routing rule ${rule.method}/${rule.currency}?`))
      return;
    await this.runAction(rule.id, () => routingApi.remove(rule.id));
  }

  private fetchPage(after: string | null) {
    const enabled = this.enabled();
    return routingApi.rules({
      method: this.method() || null,
      currency: this.currency() || null,
      enabled: enabled === '' ? null : enabled === 'true',
      limit: this.pageSize,
      after,
    });
  }

  private async runAction(id: string, action: () => Promise<unknown>): Promise<void> {
    if (!this.canManage() || this.actionBusyId()) return;
    this.actionBusyId.set(id);
    this.actionError.set(null);
    try {
      await action();
      if (this.editingRules()[0]?.id === id) this.closeForm();
      await this.page.reload();
    } catch (error) {
      this.actionError.set(toAppError(error).message);
    } finally {
      this.actionBusyId.set(null);
    }
  }
}
