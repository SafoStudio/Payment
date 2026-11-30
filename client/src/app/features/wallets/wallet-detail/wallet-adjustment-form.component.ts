import { ChangeDetectionStrategy, Component, input, output, signal } from '@angular/core';
import { toAppError } from '@core/graphql/error-handler';
import { AdjustBalanceDocument } from '@core/graphql/graphql';
import { mutate } from '@core/graphql/request';

@Component({
  selector: 'app-wallet-adjustment-form',
  templateUrl: './wallet-adjustment-form.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class WalletAdjustmentFormComponent {
  readonly walletId = input.required<string>();
  readonly currency = input.required<string>();
  readonly saved = output<void>();
  readonly cancelled = output<void>();

  protected readonly adjustAmount = signal('');
  protected readonly adjustReason = signal('');
  protected readonly adjustBusy = signal(false);
  protected readonly adjustError = signal<string | null>(null);
  private attempt: { amount: string; reason: string; key: string } | null = null;

  protected async submitAdjust(): Promise<void> {
    if (this.adjustBusy()) return;
    const amount = this.adjustAmount().trim().replace(',', '.');
    const reason = this.adjustReason().trim();
    if (!/^-?\d+(\.\d{1,4})?$/.test(amount) || Number(amount) === 0) {
      this.adjustError.set('Enter a non-zero amount with up to 4 decimals.');
      return;
    }
    if (!reason) {
      this.adjustError.set('Reason is required.');
      return;
    }
    if (this.attempt?.amount !== amount || this.attempt.reason !== reason) {
      this.attempt = { amount, reason, key: crypto.randomUUID() };
    }

    this.adjustBusy.set(true);
    this.adjustError.set(null);
    try {
      await mutate(AdjustBalanceDocument, {
        input: { walletId: this.walletId(), amount, reason, idempotencyKey: this.attempt.key },
      });
      this.saved.emit();
    } catch (error) {
      this.adjustError.set(toAppError(error).message);
    } finally {
      this.adjustBusy.set(false);
    }
  }
}
