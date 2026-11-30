import { ChangeDetectionStrategy, Component, type OnInit, signal } from '@angular/core';
import { CursorList } from '@core/graphql/cursor-list';
import { queryFromNetwork } from '@core/graphql/request';
import { RouterLink } from '@angular/router';
import {
  TransactionsDocument,
  type TransactionStatus,
  type TransactionType,
  type TransactionsQuery,
  type TransactionsQueryVariables,
} from '@core/graphql/graphql';
import { transactionStatusClass } from '@shared/utils/status';
import { formatAmount } from '@shared/utils/money';
import { formatDate } from '@shared/utils/date';

type TransactionRow = NonNullable<TransactionsQuery['transactions']['items']>[number];

interface TypeOption {
  value: TransactionType | '';
  label: string;
}

interface StatusOption {
  value: TransactionStatus | '';
  label: string;
}

@Component({
  selector: 'app-transactions-page',
  standalone: true,
  imports: [RouterLink],
  templateUrl: './transactions-page.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class TransactionsPageComponent implements OnInit {
  private readonly pageSize = 20;

  private readonly _type = signal<TransactionType | ''>('');
  private readonly _status = signal<TransactionStatus | ''>('');

  readonly type = this._type.asReadonly();
  readonly status = this._status.asReadonly();

  readonly typeOptions: readonly TypeOption[] = [
    { value: '', label: 'All types' },
    { value: 'TRANSFER', label: 'Transfer' },
    { value: 'TOP_UP', label: 'Top up' },
    { value: 'WITHDRAWAL', label: 'Withdrawal' },
    { value: 'REFUND', label: 'Refund' },
  ];

  readonly statusOptions: readonly StatusOption[] = [
    { value: '', label: 'All statuses' },
    { value: 'PENDING', label: 'Pending' },
    { value: 'COMPLETED', label: 'Completed' },
    { value: 'FAILED', label: 'Failed' },
    { value: 'CANCELLED', label: 'Cancelled' },
  ];

  protected readonly page = new CursorList(async (after) => {
    const data = await queryFromNetwork(TransactionsDocument, this.buildVariables(after));
    return data.transactions;
  });

  protected readonly formatAmount = formatAmount;
  protected readonly formatDate = formatDate;

  ngOnInit(): void {
    void this.page.reload();
  }

  onTypeChange(value: string): void {
    this._type.set(value as TransactionType | '');
    void this.page.reload();
  }

  onStatusChange(value: string): void {
    this._status.set(value as TransactionStatus | '');
    void this.page.reload();
  }

  statusClass(status: TransactionRow['status']): string {
    return transactionStatusClass(status);
  }

  private buildVariables(after: string | null): TransactionsQueryVariables {
    const type = this._type();
    const status = this._status();
    const filter =
      type || status
        ? {
            ...(type ? { type } : {}),
            ...(status ? { status } : {}),
          }
        : null;

    return {
      filter,
      limit: this.pageSize,
      after,
    };
  }
}
