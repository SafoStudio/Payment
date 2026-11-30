import {
  ChangeDetectionStrategy,
  Component,
  type OnInit,
  computed,
  inject,
  signal,
} from '@angular/core';
import { CursorList } from '@core/graphql/cursor-list';
import { queryFromNetwork } from '@core/graphql/request';
import { RouterLink } from '@angular/router';
import {
  ProvidersDocument,
  type ProviderStatus,
  type ProviderType,
  type ProvidersQuery,
  type ProvidersQueryVariables,
} from '@core/graphql/graphql';
import { AuthService } from '@core/auth/auth.service';
import { providerStatusClass } from '@shared/utils/status';
import { formatDate } from '@shared/utils/date';
import { ProviderCreateFormComponent } from './provider-create-form.component';

type ProviderRow = NonNullable<ProvidersQuery['providers']['items']>[number];

interface StatusOption {
  value: ProviderStatus | '';
  label: string;
}

interface TypeOption {
  value: ProviderType | '';
  label: string;
}

@Component({
  selector: 'app-providers-page',
  imports: [RouterLink, ProviderCreateFormComponent],
  templateUrl: './providers-page.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ProvidersPageComponent implements OnInit {
  private readonly auth = inject(AuthService);
  private readonly pageSize = 20;

  private readonly _status = signal<ProviderStatus | ''>('');
  private readonly _type = signal<ProviderType | ''>('');

  readonly status = this._status.asReadonly();
  readonly type = this._type.asReadonly();

  protected readonly createOpen = signal(false);
  readonly canManage = computed(() => this.auth.hasPermission('provider:manage:all'));
  protected readonly page = new CursorList(async (after) => {
    const data = await queryFromNetwork(ProvidersDocument, this.buildVariables(after));
    return data.providers;
  });

  readonly statusOptions: readonly StatusOption[] = [
    { value: '', label: 'All statuses' },
    { value: 'ACTIVE', label: 'Active' },
    { value: 'DEGRADED', label: 'Degraded' },
    { value: 'DISABLED', label: 'Disabled' },
  ];

  readonly typeOptions: readonly TypeOption[] = [
    { value: '', label: 'All types' },
    { value: 'CARD', label: 'Card' },
    { value: 'BANK_TRANSFER', label: 'Bank transfer' },
    { value: 'WALLET', label: 'Wallet' },
  ];

  protected readonly formatDate = formatDate;

  ngOnInit(): void {
    void this.page.reload();
  }

  onStatusChange(value: string): void {
    this._status.set(value as ProviderStatus | '');
    void this.page.reload();
  }

  onTypeChange(value: string): void {
    this._type.set(value as ProviderType | '');
    void this.page.reload();
  }

  statusClass(status: ProviderRow['status']): string {
    return providerStatusClass(status);
  }

  protected providerSaved(): void {
    this.createOpen.set(false);
    void this.page.reload();
  }

  private buildVariables(after: string | null): ProvidersQueryVariables {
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
