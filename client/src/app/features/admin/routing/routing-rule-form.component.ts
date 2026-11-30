import {
  ChangeDetectionStrategy,
  Component,
  input,
  output,
  signal,
  type OnInit,
} from '@angular/core';
import type { PaymentMethod } from '@core/graphql/graphql';
import { toAppError } from '@core/graphql/error-handler';
import { paymentMethods, routingApi, type RoutingRuleRow } from './routing.api';

@Component({
  selector: 'app-routing-rule-form',
  templateUrl: './routing-rule-form.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class RoutingRuleFormComponent implements OnInit {
  readonly rule = input<RoutingRuleRow>();
  readonly saved = output<void>();
  readonly cancelled = output<void>();

  protected readonly methods = paymentMethods;
  protected readonly method = signal<PaymentMethod>('CARD');
  protected readonly currency = signal('EUR');
  protected readonly providerId = signal('');
  protected readonly priority = signal('100');
  protected readonly weight = signal('100');
  protected readonly enabled = signal(true);
  protected readonly providers = signal<Awaited<ReturnType<typeof routingApi.providerOptions>>>([]);
  protected readonly loading = signal(false);
  protected readonly saving = signal(false);
  protected readonly error = signal<string | null>(null);

  ngOnInit(): void {
    const rule = this.rule();
    if (rule) {
      this.priority.set(String(rule.priority));
      this.weight.set(String(rule.weight));
      this.enabled.set(rule.enabled);
    } else {
      void this.loadProviders();
    }
  }

  protected async loadProviders(): Promise<void> {
    this.loading.set(true);
    this.error.set(null);
    try {
      const providers = await routingApi.providerOptions();
      this.providers.set(providers);
      this.providerId.set(providers[0]?.value ?? '');
    } catch (error) {
      this.error.set(toAppError(error).message);
    } finally {
      this.loading.set(false);
    }
  }

  protected async save(): Promise<void> {
    const rule = this.rule();
    if (this.saving() || (!rule && !this.providerId())) return;
    this.saving.set(true);
    this.error.set(null);
    const settings = { priority: Number(this.priority()), weight: Number(this.weight()) };
    try {
      if (rule) {
        await routingApi.update(rule.id, { ...settings, enabled: this.enabled() });
      } else {
        await routingApi.create({
          ...settings,
          method: this.method(),
          currency: this.currency().trim().toUpperCase(),
          providerId: this.providerId(),
        });
      }
      this.saved.emit();
    } catch (error) {
      this.error.set(toAppError(error).message);
    } finally {
      this.saving.set(false);
    }
  }
}
