import { ChangeDetectionStrategy, Component, type OnInit, signal } from '@angular/core';
import { CursorList } from '@core/graphql/cursor-list';
import { queryFromNetwork } from '@core/graphql/request';
import {
  NotificationsDocument,
  type NotificationStatus,
  type NotificationType,
  type NotificationsQueryVariables,
} from '@core/graphql/graphql';
import { formatDate } from '@shared/utils/date';

interface StatusOption {
  value: NotificationStatus | '';
  label: string;
}

interface TypeOption {
  value: NotificationType | '';
  label: string;
}

@Component({
  selector: 'app-notifications-page',
  standalone: true,
  imports: [],
  templateUrl: './notifications-page.component.html',
  styleUrl: './notifications-page.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class NotificationsPageComponent implements OnInit {
  private readonly pageSize = 20;

  private readonly _status = signal<NotificationStatus | ''>('');
  private readonly _type = signal<NotificationType | ''>('');

  readonly status = this._status.asReadonly();
  readonly type = this._type.asReadonly();

  protected readonly page = new CursorList(async (after) => {
    const data = await queryFromNetwork(NotificationsDocument, this.buildVariables(after));
    return data.notifications;
  });

  readonly statusOptions: readonly StatusOption[] = [
    { value: '', label: 'All statuses' },
    { value: 'PENDING', label: 'Pending' },
    { value: 'SENT', label: 'Sent' },
    { value: 'FAILED', label: 'Failed' },
    { value: 'CANCELLED', label: 'Cancelled' },
  ];

  readonly typeOptions: readonly TypeOption[] = [
    { value: '', label: 'All types' },
    { value: 'PAYMENT_RECEIVED', label: 'Payment received' },
    { value: 'PAYMENT_FAILED', label: 'Payment failed' },
    { value: 'REFUND_PROCESSED', label: 'Refund processed' },
    { value: 'REFUND_FAILED', label: 'Refund failed' },
  ];

  protected readonly formatDate = formatDate;

  ngOnInit(): void {
    void this.page.reload();
  }

  onStatusChange(value: string): void {
    this._status.set(value as NotificationStatus | '');
    void this.page.reload();
  }

  onTypeChange(value: string): void {
    this._type.set(value as NotificationType | '');
    void this.page.reload();
  }

  statusClass(status: string): string {
    switch (status) {
      case 'SENT':
        return 'status--succeeded';
      case 'PENDING':
        return 'status--pending';
      case 'FAILED':
        return 'status--failed';
      case 'CANCELLED':
        return 'status--cancelled';
      default:
        return '';
    }
  }

  private buildVariables(after: string | null): NotificationsQueryVariables {
    const status = this._status();
    const type = this._type();
    return {
      status: status || null,
      type: type || null,
      limit: this.pageSize,
      after,
    };
  }
}
