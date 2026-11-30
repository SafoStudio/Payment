import { ChangeDetectionStrategy, Component, type OnInit, signal } from '@angular/core';
import { CursorList } from '@core/graphql/cursor-list';
import { queryFromNetwork } from '@core/graphql/request';
import { RouterLink } from '@angular/router';
import {
  PaymentsDocument,
  type PaymentStatus,
  type PaymentsQuery,
  type PaymentsQueryVariables,
} from '@core/graphql/graphql';
import { paymentStatusClass } from '@shared/utils/status';
import { formatAmount } from '@shared/utils/money';
import { formatDate } from '@shared/utils/date';

type PaymentRow = NonNullable<PaymentsQuery['payments']['items']>[number];

interface StatusOption {
  value: PaymentStatus | '';
  label: string;
}

@Component({
  selector: 'app-payments-page',
  standalone: true,
  imports: [RouterLink],
  templateUrl: './payments-page.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class PaymentsPageComponent implements OnInit {
  private readonly pageSize = 20;

  private readonly _status = signal<PaymentStatus | ''>('');

  readonly status = this._status.asReadonly();

  readonly statusOptions: readonly StatusOption[] = [
    { value: '', label: 'All statuses' },
    { value: 'PENDING', label: 'Pending' },
    { value: 'PROCESSING', label: 'Processing' },
    { value: 'SUCCEEDED', label: 'Succeeded' },
    { value: 'FAILED', label: 'Failed' },
    { value: 'REFUNDED', label: 'Refunded' },
    { value: 'CANCELLED', label: 'Cancelled' },
  ];

  protected readonly page = new CursorList(async (after) => {
    const data = await queryFromNetwork(PaymentsDocument, this.buildVariables(after));
    return data.payments;
  });

  protected readonly formatAmount = formatAmount;
  protected readonly formatDate = formatDate;

  ngOnInit(): void {
    void this.page.reload();
  }

  onStatusChange(value: string): void {
    this._status.set(value as PaymentStatus | '');
    void this.page.reload();
  }

  statusClass(status: PaymentRow['status']): string {
    return paymentStatusClass(status);
  }

  private buildVariables(after: string | null): PaymentsQueryVariables {
    const status = this._status();
    return {
      filter: status ? { status } : null,
      limit: this.pageSize,
      after,
    };
  }
}
