import { ChangeDetectionStrategy, Component, signal } from '@angular/core';
import type { PaymentMethod, ResolveProviderQuery } from '@core/graphql/graphql';
import { toAppError } from '@core/graphql/error-handler';
import { paymentMethods, routingApi } from './routing.api';

@Component({
  selector: 'app-routing-resolver',
  templateUrl: './routing-resolver.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class RoutingResolverComponent {
  protected readonly methodOptionsRequired = paymentMethods;
  protected readonly resolveMethod = signal<PaymentMethod>('CARD');
  protected readonly resolveCurrency = signal('EUR');
  protected readonly resolveAmount = signal('100.00');
  protected readonly resolving = signal(false);
  protected readonly resolveError = signal<string | null>(null);
  protected readonly resolved = signal<ResolveProviderQuery['resolveProvider'] | null>(null);

  protected async resolve(): Promise<void> {
    if (this.resolving()) return;
    this.resolving.set(true);
    this.resolveError.set(null);
    this.resolved.set(null);
    try {
      this.resolved.set(
        await routingApi.resolve({
          method: this.resolveMethod(),
          currency: this.resolveCurrency().trim().toUpperCase(),
          amount: this.resolveAmount().trim(),
        }),
      );
    } catch (error) {
      this.resolveError.set(toAppError(error).message);
    } finally {
      this.resolving.set(false);
    }
  }
}
