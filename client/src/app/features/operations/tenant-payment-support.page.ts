import { UiTextPipe } from '@core/localization/ui-text.pipe';
import { ChangeDetectionStrategy, Component, effect, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { OrganizationApi } from '@core/graphql/organization-api';
import {
  GrantPaymentSupportDocument,
  PaymentSupportGrantsDocument,
  RevokePaymentSupportDocument,
  type PaymentSupportGrantsQuery,
} from '@core/graphql/graphql';
import type { OrganizationScope } from '@core/graphql/request-lifetime';
import { OrganizationContext } from '@core/organization/organization-context';
import { toErrorMessage } from '@shared/utils/error';

@Component({
  selector: 'app-tenant-payment-support',
  imports: [UiTextPipe, FormsModule],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <section class="ui-section">
      <h2>{{ 'Payment support access' | uiText }}</h2>
      <p>{{ 'A support operator can read the timeline of one payment for one hour.' | uiText }}</p>
      <form class="ui-form" (ngSubmit)="lookup()">
        <label class="ui-field">
          {{ 'Payment ID' | uiText }}
          <input
            class="ui-control"
            name="payment"
            [(ngModel)]="paymentId"
            (ngModelChange)="grants.set(null)"
          />
        </label>
        <button class="ui-button" [disabled]="busy() || !paymentId.trim()">
          {{ 'List active grants' | uiText }}
        </button>
      </form>
      @if (grants(); as entries) {
        <form class="ui-form" (ngSubmit)="grant()">
          <label class="ui-field">
            {{ 'Support operator ID' | uiText }}
            <input class="ui-control" name="operator" [(ngModel)]="supportUserId" />
          </label>
          <button class="ui-button" [disabled]="busy() || !supportUserId.trim()">
            {{ 'Grant access' | uiText }}
          </button>
        </form>
        @for (entry of entries; track entry.id) {
          <p>
            {{ entry.id }} · {{ entry.supportUserId }} {{ '· Expires' | uiText }}
            {{ entry.expiresAt }}
            <button
              type="button"
              class="ui-button ui-button--secondary"
              [disabled]="busy()"
              (click)="revoke(entry.id)"
            >
              {{ 'Revoke' | uiText }}
            </button>
          </p>
        } @empty {
          <p>{{ 'No active grants for this payment.' | uiText }}</p>
        }
      }
      @if (error()) {
        <p class="ui-alert" role="alert">{{ error() | uiText }}</p>
      }
    </section>
  `,
})
export class TenantPaymentSupportPage {
  private readonly context = inject(OrganizationContext);
  private readonly api = inject(OrganizationApi);
  protected readonly busy = signal(false);
  protected readonly error = signal('');
  protected readonly grants = signal<PaymentSupportGrantsQuery['paymentSupportGrants'] | null>(
    null,
  );
  protected paymentId = '';
  protected supportUserId = '';

  constructor() {
    effect(() => {
      this.context.scope();
      this.grants.set(null);
      this.error.set('');
      this.busy.set(false);
      this.paymentId = '';
      this.supportUserId = '';
    });
  }

  protected async lookup(): Promise<void> {
    await this.run();
  }

  protected async grant(): Promise<void> {
    const supportUserId = this.supportUserId.trim();
    await this.run((scope, paymentId) =>
      this.api.mutate(GrantPaymentSupportDocument, { paymentId, supportUserId }, scope),
    );
  }

  protected async revoke(grantId: string): Promise<void> {
    await this.run((scope) => this.api.mutate(RevokePaymentSupportDocument, { grantId }, scope));
  }

  private async run(
    change?: (scope: OrganizationScope, paymentId: string) => Promise<unknown>,
  ): Promise<void> {
    const scope = this.context.scope();
    const paymentId = this.paymentId.trim();
    if (!scope || !paymentId || this.busy()) return;
    this.error.set('');
    this.busy.set(true);
    try {
      await change?.(scope, paymentId);
      const result = await this.api.query(PaymentSupportGrantsDocument, { paymentId }, scope);
      if (this.context.isCurrent(scope) && this.paymentId.trim() === paymentId)
        this.grants.set(result.paymentSupportGrants);
    } catch (failure) {
      if (this.context.isCurrent(scope))
        this.error.set(toErrorMessage(failure, 'Support request unavailable'));
    } finally {
      if (this.context.isCurrent(scope)) this.busy.set(false);
    }
  }
}
