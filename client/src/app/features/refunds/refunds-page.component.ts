import { ChangeDetectionStrategy, Component, type OnInit, signal } from '@angular/core';
import { CursorList } from '@core/graphql/cursor-list';
import { queryFromNetwork } from '@core/graphql/request';
import { RouterLink } from '@angular/router';
import {
  RefundsDocument,
  type RefundStatus,
  type RefundsQuery,
  type RefundsQueryVariables,
} from '@core/graphql/graphql';
import { refundStatusClass } from '@shared/utils/status';
import { formatAmount } from '@shared/utils/money';
import { formatDate } from '@shared/utils/date';

type RefundRow = NonNullable<RefundsQuery['refunds']['items']>[number];

interface StatusOption {
  value: RefundStatus | '';
  label: string;
}

@Component({
  selector: 'app-refunds-page',
  standalone: true,
  imports: [RouterLink],
  templateUrl: './refunds-page.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class RefundsPageComponent implements OnInit {
  private readonly pageSize = 20;

  private readonly _status = signal<RefundStatus | ''>('');

  readonly status = this._status.asReadonly();

  readonly statusOptions: readonly StatusOption[] = [
    { value: '', label: 'All statuses' },
    { value: 'PENDING', label: 'Pending' },
    { value: 'PROCESSING', label: 'Processing' },
    { value: 'COMPLETED', label: 'Completed' },
    { value: 'FAILED', label: 'Failed' },
    { value: 'REJECTED', label: 'Rejected' },
  ];

  protected readonly page = new CursorList(async (after) => {
    const data = await queryFromNetwork(RefundsDocument, this.buildVariables(after));
    return data.refunds;
  });

  protected readonly formatAmount = formatAmount;
  protected readonly formatDate = formatDate;

  ngOnInit(): void {
    void this.page.reload();
  }

  onStatusChange(value: string): void {
    this._status.set(value as RefundStatus | '');
    void this.page.reload();
  }

  statusClass(status: RefundRow['status']): string {
    return refundStatusClass(status);
  }

  private buildVariables(after: string | null): RefundsQueryVariables {
    const status = this._status();
    return {
      filter: status ? { status } : null,
      limit: this.pageSize,
      after,
    };
  }
}
