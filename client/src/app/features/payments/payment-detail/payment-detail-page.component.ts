import {
  ChangeDetectionStrategy,
  Component,
  DestroyRef,
  computed,
  inject,
  signal,
  type OnInit,
} from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { exhaustMap, filter, timer } from 'rxjs';
import { AuthService } from '@core/auth/auth.service';
import { PAGE_PERMISSIONS } from '@core/auth/page-permissions';
import { toAppError, type AppError } from '@core/graphql/error-handler';
import { formatDate } from '@shared/utils/date';
import { formatAmount } from '@shared/utils/money';
import { paymentStatusClass, refundStatusClass } from '@shared/utils/status';
import { paymentDetailsApi, type PaymentDetails, type PaymentRefund } from './payment-detail.api';
import { PaymentRefundFormComponent } from './payment-refund-form.component';

@Component({
  selector: 'app-payment-detail-page',
  imports: [RouterLink, PaymentRefundFormComponent],
  templateUrl: './payment-detail-page.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class PaymentDetailPageComponent implements OnInit {
  private readonly route = inject(ActivatedRoute);
  private readonly router = inject(Router);
  private readonly auth = inject(AuthService);
  private readonly destroyRef = inject(DestroyRef);
  private readonly paymentId = this.route.snapshot.paramMap.get('id') ?? '';
  private paymentRequest = 0;
  private refundsRequest = 0;

  protected readonly payment = signal<PaymentDetails | null>(null);
  protected readonly refunds = signal<readonly PaymentRefund[]>([]);
  protected readonly loading = signal(true);
  protected readonly error = signal<AppError | null>(null);
  protected readonly refundsLoading = signal(true);
  protected readonly refundsError = signal<AppError | null>(null);
  protected readonly actionBusy = signal(false);
  protected readonly actionError = signal<string | null>(null);
  protected readonly refundFormOpen = signal(false);

  protected readonly canCancel = computed(
    () => this.auth.hasPermission('payment:cancel') && this.payment()?.status === 'PENDING',
  );
  protected readonly canCreateRefund = computed(
    () => this.auth.hasPermission('refund:create') && this.payment()?.status === 'SUCCEEDED',
  );
  protected readonly canReadRefunds = computed(() =>
    this.auth.hasAnyPermission([...PAGE_PERMISSIONS.refunds]),
  );
  protected readonly refundsEmpty = computed(() => this.refunds().length === 0);
  protected readonly formatAmount = formatAmount;
  protected readonly formatDate = formatDate;
  protected readonly statusClass = paymentStatusClass;
  protected readonly refundStatusClass = refundStatusClass;

  ngOnInit(): void {
    void this.load();
    if (this.canReadRefunds()) void this.reloadRefunds();
    timer(2000, 2000)
      .pipe(
        filter(
          () =>
            !this.loading() &&
            !this.actionBusy() &&
            (this.isInProgress(this.payment()?.status) ||
              this.refunds().some((row) => this.isInProgress(row.status))),
        ),
        exhaustMap(() => this.refresh(true)),
        takeUntilDestroyed(this.destroyRef),
      )
      .subscribe();
  }

  protected async load(): Promise<void> {
    this.loading.set(true);
    this.error.set(null);
    try {
      await this.readPayment();
    } catch (error) {
      this.error.set(toAppError(error));
    } finally {
      this.loading.set(false);
    }
  }

  protected async reloadRefunds(silent = false): Promise<void> {
    if (!this.canReadRefunds() || (silent && this.refundsLoading())) return;
    const request = ++this.refundsRequest;
    if (!silent) {
      this.refundsLoading.set(true);
      this.refundsError.set(null);
    }
    try {
      const refunds = await paymentDetailsApi.refunds(this.paymentId);
      if (request === this.refundsRequest) this.refunds.set(refunds);
    } catch (error) {
      if (!silent && request === this.refundsRequest) this.refundsError.set(toAppError(error));
    } finally {
      if (!silent && request === this.refundsRequest) this.refundsLoading.set(false);
    }
  }

  protected async cancel(): Promise<void> {
    if (!this.canCancel() || this.actionBusy()) return;
    this.actionBusy.set(true);
    this.actionError.set(null);
    try {
      await paymentDetailsApi.cancel(this.paymentId);
      await this.refresh();
    } catch (error) {
      this.actionError.set(toAppError(error).message);
    } finally {
      this.actionBusy.set(false);
    }
  }

  protected async refundSaved(): Promise<void> {
    this.refundFormOpen.set(false);
    this.actionError.set(null);
    await this.refresh();
  }

  protected typeLabel(type: string): string {
    switch (type) {
      case 'TRANSFER':
        return 'Transfer';
      case 'TOP_UP':
        return 'Top up';
      case 'WITHDRAWAL':
        return 'Withdrawal';
      case 'REFUND':
        return 'Refund';
      case 'PAYMENT':
        return 'Payment';
      default:
        return type;
    }
  }

  protected back(): void {
    void this.router.navigate(['/payments']);
  }

  private async refresh(silent = false): Promise<void> {
    await Promise.all([this.refreshPayment(silent), this.reloadRefunds(silent)]);
  }

  private async refreshPayment(silent: boolean): Promise<void> {
    try {
      await this.readPayment();
    } catch (error) {
      if (!silent) this.actionError.set(toAppError(error).message);
    }
  }

  private async readPayment(): Promise<void> {
    const request = ++this.paymentRequest;
    const payment = await paymentDetailsApi.get(this.paymentId);
    if (request === this.paymentRequest) this.payment.set(payment);
  }

  private isInProgress(status: string | undefined): boolean {
    return status === 'PENDING' || status === 'PROCESSING';
  }
}
