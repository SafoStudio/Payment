import {
  ChangeDetectionStrategy,
  Component,
  input,
  output,
  signal,
  type OnInit,
} from '@angular/core';
import { toAppError } from '@core/graphql/error-handler';
import { paymentDetailsApi, type PaymentDetails } from './payment-detail.api';

@Component({
  selector: 'app-payment-refund-form',
  templateUrl: './payment-refund-form.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class PaymentRefundFormComponent implements OnInit {
  readonly payment = input.required<PaymentDetails>();
  readonly saved = output<void>();
  readonly cancelled = output<void>();

  protected readonly amount = signal('');
  protected readonly reason = signal('');
  protected readonly submitting = signal(false);
  protected readonly error = signal<string | null>(null);
  private attempt: { amount: string; reason: string; key: string } | null = null;

  ngOnInit(): void {
    this.amount.set(this.payment().amount);
  }

  protected async submit(): Promise<void> {
    if (this.submitting()) return;
    const payment = this.payment();
    const amount = this.amount().trim().replace(',', '.');
    const reason = this.reason().trim();
    if (!/^\d+(\.\d{1,4})?$/.test(amount) || Number(amount) <= 0) {
      this.error.set('Enter a positive amount with up to 4 decimals.');
      return;
    }
    if (Number(amount) > Number(payment.amount)) {
      this.error.set('Refund amount cannot exceed the payment amount.');
      return;
    }
    if (reason.length > 500) {
      this.error.set('Reason is too long (max 500 characters).');
      return;
    }
    if (this.attempt?.amount !== amount || this.attempt.reason !== reason) {
      this.attempt = { amount, reason, key: crypto.randomUUID() };
    }
    this.error.set(null);
    this.submitting.set(true);
    try {
      await paymentDetailsApi.createRefund({
        paymentId: payment.id,
        amount,
        currency: payment.currency,
        reason: reason || null,
        idempotencyKey: this.attempt.key,
      });
      this.saved.emit();
    } catch (error) {
      this.error.set(toAppError(error).message);
    } finally {
      this.submitting.set(false);
    }
  }
}
