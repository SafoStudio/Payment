import { ChangeDetectionStrategy, Component, type OnInit, signal } from '@angular/core';
import { CursorList } from '@core/graphql/cursor-list';
import { queryFromNetwork } from '@core/graphql/request';
import { AuditLogsDocument, type AuditLogsQueryVariables } from '@core/graphql/graphql';
import { formatDate } from '@shared/utils/date';

interface EntityTypeOption {
  value: string;
  label: string;
}

interface ActionOption {
  value: string;
  label: string;
}

@Component({
  selector: 'app-audit-log-page',
  standalone: true,
  templateUrl: './audit-log-page.component.html',
  styleUrl: './audit-log-page.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class AuditLogPageComponent implements OnInit {
  private readonly pageSize = 20;

  private readonly _entityType = signal('');
  private readonly _action = signal('');
  private readonly _userId = signal('');
  private appliedUserId = '';

  private readonly _expandedId = signal<string | null>(null);

  readonly entityType = this._entityType.asReadonly();
  readonly action = this._action.asReadonly();
  readonly userId = this._userId.asReadonly();
  readonly expandedId = this._expandedId.asReadonly();

  readonly entityTypeOptions: readonly EntityTypeOption[] = [
    { value: '', label: 'All entities' },
    { value: 'WALLET', label: 'Wallet' },
    { value: 'PAYMENT', label: 'Payment' },
    { value: 'REFUND', label: 'Refund' },
    { value: 'TRANSACTION', label: 'Transaction' },
    { value: 'USER', label: 'User' },
  ];

  readonly actionOptions: readonly ActionOption[] = [
    { value: '', label: 'All actions' },
    { value: 'ADJUST_BALANCE', label: 'Adjust balance' },
    { value: 'BLOCK', label: 'Block' },
    { value: 'UNBLOCK', label: 'Unblock' },
    { value: 'CLOSE', label: 'Close' },
    { value: 'UPDATE', label: 'Update' },
    { value: 'DELETE', label: 'Delete' },
  ];

  protected readonly page = new CursorList(async (after) => {
    const data = await queryFromNetwork(AuditLogsDocument, this.buildVariables(after));
    return data.auditLogs;
  });

  protected readonly formatDate = formatDate;

  ngOnInit(): void {
    void this.reload();
  }

  protected reload(): Promise<void> {
    this.appliedUserId = this.userId();
    this._expandedId.set(null);
    return this.page.reload();
  }

  onEntityTypeChange(value: string): void {
    this._entityType.set(value);
    void this.reload();
  }

  onActionChange(value: string): void {
    this._action.set(value);
    void this.reload();
  }

  onUserIdInput(value: string): void {
    this._userId.set(value.trim());
  }

  applyUserIdFilter(): void {
    void this.reload();
  }

  toggleExpand(id: string): void {
    this._expandedId.update((cur) => (cur === id ? null : id));
  }

  prettyJson(raw: string | null): string {
    if (!raw) return '—';
    try {
      return JSON.stringify(JSON.parse(raw), null, 2);
    } catch {
      return raw;
    }
  }

  private buildVariables(after: string | null): AuditLogsQueryVariables {
    const entityType = this._entityType();
    const action = this._action();
    const userId = this.appliedUserId;
    return {
      entityType: entityType || null,
      action: action || null,
      userId: userId || null,
      limit: this.pageSize,
      after,
    };
  }
}
