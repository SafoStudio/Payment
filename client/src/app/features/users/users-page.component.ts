import { UiTextPipe } from '@core/localization/ui-text.pipe';
import { ChangeDetectionStrategy, Component, type OnInit, signal } from '@angular/core';
import { CursorList } from '@core/graphql/cursor-list';
import { queryFromNetwork } from '@core/graphql/request';
import { RouterLink } from '@angular/router';
import {
  UsersDocument,
  type UserStatus,
  type PlatformRole,
  type UsersQuery,
  type UsersQueryVariables,
} from '@core/graphql/graphql';
import { userStatusClass } from '@shared/utils/status';
import { UiDatePipe } from '@core/localization/ui-date.pipe';

type UserRow = NonNullable<UsersQuery['users']['items']>[number];

interface StatusOption {
  value: UserStatus | '';
  label: string;
}

interface RoleOption {
  value: string;
  label: string;
}

@Component({
  selector: 'app-users-page',
  standalone: true,
  imports: [UiDatePipe, UiTextPipe, RouterLink],
  templateUrl: './users-page.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class UsersPageComponent implements OnInit {
  private readonly pageSize = 20;

  private readonly _status = signal<UserStatus | ''>('');
  private readonly _roleCode = signal<string>('');

  readonly status = this._status.asReadonly();
  readonly roleCode = this._roleCode.asReadonly();

  readonly statusOptions: readonly StatusOption[] = [
    { value: '', label: 'All statuses' },
    { value: 'ACTIVE', label: 'Active' },
    { value: 'BLOCKED', label: 'Blocked' },
    { value: 'DELETED', label: 'Deleted' },
  ];

  readonly roleOptions: readonly RoleOption[] = [
    { value: '', label: 'All roles' },
    { value: 'PLATFORM_ADMIN', label: 'Admin' },
    { value: 'PLATFORM_FINANCE', label: 'Finance' },
    { value: 'PLATFORM_SUPPORT', label: 'Support' },
    { value: 'PLATFORM_RISK', label: 'Risk' },
  ];

  protected readonly page = new CursorList(async (after) => {
    const data = await queryFromNetwork(UsersDocument, this.buildVariables(after));
    return data.users;
  });

  ngOnInit(): void {
    void this.page.reload();
  }

  onStatusChange(value: string): void {
    this._status.set(value as UserStatus | '');
    void this.page.reload();
  }

  onRoleChange(value: string): void {
    this._roleCode.set(value);
    void this.page.reload();
  }

  statusClass(status: UserRow['status']): string {
    return userStatusClass(status);
  }

  private buildVariables(after: string | null): UsersQueryVariables {
    const status = this._status();
    const roleCode = this._roleCode();
    const filter =
      status || roleCode
        ? {
            ...(status ? { status } : {}),
            ...(roleCode ? { platformRole: roleCode as PlatformRole } : {}),
          }
        : null;

    return {
      filter,
      limit: this.pageSize,
      after,
    };
  }
}
