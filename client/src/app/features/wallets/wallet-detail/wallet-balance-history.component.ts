import { ChangeDetectionStrategy, Component, input, type OnInit } from '@angular/core';
import { RouterLink } from '@angular/router';
import { CursorList } from '@core/graphql/cursor-list';
import { BalanceHistoryDocument } from '@core/graphql/graphql';
import { queryFromNetwork } from '@core/graphql/request';
import { formatDate } from '@shared/utils/date';
import { formatAmount } from '@shared/utils/money';

@Component({
  selector: 'app-wallet-balance-history',
  imports: [RouterLink],
  templateUrl: './wallet-balance-history.component.html',
  styleUrl: './wallet-balance-history.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class WalletBalanceHistoryComponent implements OnInit {
  readonly walletId = input.required<string>();

  protected readonly page = new CursorList(async (after) => {
    const { balanceHistory } = await queryFromNetwork(BalanceHistoryDocument, {
      walletId: this.walletId(),
      limit: 20,
      after,
    });
    return balanceHistory;
  });
  protected readonly formatAmount = formatAmount;
  protected readonly formatDate = formatDate;

  ngOnInit(): void {
    void this.reload();
  }

  reload(): Promise<void> {
    return this.page.reload();
  }

  protected formatDelta(amount: string, currency: string): string {
    const value = Number(amount);
    if (!Number.isFinite(value)) return amount;
    const formatted = new Intl.NumberFormat(undefined, {
      style: 'currency',
      currency,
    }).format(Math.abs(value));
    return value >= 0 ? `+${formatted}` : `-${formatted}`;
  }

  protected operationLabel(type: string): string {
    switch (type) {
      case 'TRANSFER_DEBIT':
        return 'Transfer out';
      case 'TRANSFER_CREDIT':
        return 'Transfer in';
      case 'TOP_UP_CREDIT':
        return 'Top up';
      case 'FEE_DEBIT':
        return 'Fee charged';
      case 'FEE_CREDIT':
        return 'Fee received';
      case 'ADJUSTMENT_DEBIT':
        return 'Adjustment (debit)';
      case 'ADJUSTMENT_CREDIT':
        return 'Adjustment (credit)';
      default:
        return type;
    }
  }

  protected operationClass(type: string): string {
    return type.endsWith('_DEBIT')
      ? 'wallet-history__delta--debit'
      : 'wallet-history__delta--credit';
  }
}
