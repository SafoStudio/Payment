import {
  ChangeDetectionStrategy,
  Component,
  computed,
  inject,
  signal,
  viewChild,
  type OnInit,
} from '@angular/core';
import { ActivatedRoute, RouterLink } from '@angular/router';
import { AuthService } from '@core/auth/auth.service';
import { toAppError, type AppError } from '@core/graphql/error-handler';
import {
  BlockWalletDocument,
  CloseWalletDocument,
  UnblockWalletDocument,
  WalletDocument,
  type WalletQuery,
} from '@core/graphql/graphql';
import { mutate, queryFromNetwork } from '@core/graphql/request';
import { formatDate } from '@shared/utils/date';
import { formatAmount } from '@shared/utils/money';
import { walletStatusClass } from '@shared/utils/status';
import { WalletAdjustmentFormComponent } from './wallet-adjustment-form.component';
import { WalletBalanceHistoryComponent } from './wallet-balance-history.component';

const walletActions = {
  block: (id: string) => mutate(BlockWalletDocument, { id }),
  unblock: (id: string) => mutate(UnblockWalletDocument, { id }),
  close: (id: string) => mutate(CloseWalletDocument, { id }),
};

@Component({
  selector: 'app-wallet-detail-page',
  imports: [RouterLink, WalletAdjustmentFormComponent, WalletBalanceHistoryComponent],
  templateUrl: './wallet-detail-page.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class WalletDetailPageComponent implements OnInit {
  private readonly auth = inject(AuthService);
  private readonly walletId = inject(ActivatedRoute).snapshot.paramMap.get('id') ?? '';
  private readonly history = viewChild(WalletBalanceHistoryComponent);

  protected readonly wallet = signal<WalletQuery['wallet'] | null>(null);
  protected readonly walletLoading = signal(true);
  protected readonly walletError = signal<AppError | null>(null);
  protected readonly statusBusy = signal(false);
  protected readonly statusError = signal<string | null>(null);
  protected readonly adjustOpen = signal(false);
  protected readonly canManage = computed(() => this.auth.hasPermission('wallet:block'));
  protected readonly canAdjust = computed(() => this.auth.hasRole('ADMIN'));
  protected readonly formatAmount = formatAmount;
  protected readonly formatDate = formatDate;
  protected readonly statusClass = walletStatusClass;

  ngOnInit(): void {
    void this.reloadWallet();
  }

  protected async reloadWallet(): Promise<void> {
    this.walletLoading.set(true);
    this.walletError.set(null);
    try {
      await this.refreshWallet();
    } catch (error) {
      this.walletError.set(toAppError(error));
    } finally {
      this.walletLoading.set(false);
    }
  }

  protected async changeStatus(action: keyof typeof walletActions): Promise<void> {
    if (!this.canManage() || this.statusBusy() || this.adjustOpen()) return;
    this.statusBusy.set(true);
    this.statusError.set(null);
    try {
      await walletActions[action](this.walletId);
      await this.refreshWallet();
    } catch (error) {
      this.statusError.set(toAppError(error).message);
    } finally {
      this.statusBusy.set(false);
    }
  }

  protected async adjustmentSaved(): Promise<void> {
    this.adjustOpen.set(false);
    this.statusBusy.set(true);
    this.statusError.set(null);
    try {
      await Promise.all([this.refreshWallet(), this.history()?.reload()]);
    } catch (error) {
      this.statusError.set(toAppError(error).message);
    } finally {
      this.statusBusy.set(false);
    }
  }

  private async refreshWallet(): Promise<void> {
    const { wallet } = await queryFromNetwork(WalletDocument, { id: this.walletId });
    this.wallet.set(wallet);
  }
}
