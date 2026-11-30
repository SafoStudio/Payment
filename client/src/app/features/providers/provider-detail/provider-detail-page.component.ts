import {
  ChangeDetectionStrategy,
  Component,
  computed,
  inject,
  signal,
  type OnInit,
} from '@angular/core';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { AuthService } from '@core/auth/auth.service';
import { toAppError, type AppError } from '@core/graphql/error-handler';
import type { ProviderStatus, ProviderType } from '@core/graphql/graphql';
import { formatDate } from '@shared/utils/date';
import { providerStatusClass } from '@shared/utils/status';
import { ProviderCapabilitiesComponent } from './provider-capabilities.component';
import { ProviderCredentialsComponent } from './provider-credentials.component';
import { providerDetailsApi, type ProviderDetails } from './provider-detail.api';

@Component({
  selector: 'app-provider-detail-page',
  imports: [RouterLink, ProviderCapabilitiesComponent, ProviderCredentialsComponent],
  templateUrl: './provider-detail-page.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ProviderDetailPageComponent implements OnInit {
  private readonly route = inject(ActivatedRoute);
  private readonly router = inject(Router);
  private readonly auth = inject(AuthService);

  protected readonly providerId = this.route.snapshot.paramMap.get('id') ?? '';
  protected readonly provider = signal<ProviderDetails | null>(null);
  protected readonly loading = signal(true);
  protected readonly error = signal<AppError | null>(null);
  protected readonly actionBusy = signal(false);
  protected readonly actionError = signal<string | null>(null);
  protected readonly editOpen = signal(false);
  protected readonly editName = signal('');
  protected readonly editType = signal<ProviderType>('CARD');
  protected readonly editConfig = signal('');
  protected readonly canManage = computed(() => this.auth.hasPermission('provider:manage:all'));
  protected readonly typeOptions: readonly ProviderType[] = ['CARD', 'BANK_TRANSFER', 'WALLET'];
  protected readonly formatDate = formatDate;
  protected readonly statusClass = providerStatusClass;

  ngOnInit(): void {
    void this.load();
  }

  protected async load(): Promise<void> {
    this.loading.set(true);
    this.error.set(null);
    try {
      if (!this.providerId) throw new Error('Missing provider id.');
      await this.refresh();
    } catch (error) {
      this.error.set(toAppError(error));
    } finally {
      this.loading.set(false);
    }
  }

  protected async reloadProvider(): Promise<void> {
    try {
      await this.refresh();
    } catch (error) {
      this.actionError.set(toAppError(error).message);
    }
  }

  protected toggleEdit(): void {
    const provider = this.provider();
    if (!provider || this.actionBusy()) return;
    this.actionError.set(null);
    if (!this.editOpen()) {
      this.editName.set(provider.name);
      this.editType.set(provider.type);
      this.editConfig.set(provider.config ?? '');
    }
    this.editOpen.update((open) => !open);
  }

  protected async saveEdit(): Promise<void> {
    const provider = this.provider();
    if (!provider) return;
    await this.run(async () => {
      await providerDetailsApi.update(provider.id, {
        name: this.editName().trim(),
        adapterKey: provider.adapterKey,
        type: this.editType(),
        config: this.editConfig().trim() || null,
      });
      this.editOpen.set(false);
      await this.refresh();
    });
  }

  protected async setStatus(status: ProviderStatus): Promise<void> {
    await this.run(async () => {
      await providerDetailsApi.setStatus(this.providerId, status);
      await this.refresh();
    });
  }

  protected async markChecked(): Promise<void> {
    await this.run(async () => {
      await providerDetailsApi.markChecked(this.providerId);
      await this.refresh();
    });
  }

  protected async deleteProvider(): Promise<void> {
    const provider = this.provider();
    if (
      !provider ||
      this.actionBusy() ||
      !confirm(`Delete provider ${provider.code}? This cannot be undone.`)
    )
      return;
    await this.run(async () => {
      await providerDetailsApi.remove(provider.id);
      await this.router.navigate(['/providers']);
    });
  }

  protected back(): void {
    void this.router.navigate(['/providers']);
  }

  private async refresh(): Promise<void> {
    this.provider.set((await providerDetailsApi.get(this.providerId)) ?? null);
  }

  private async run(action: () => Promise<void>): Promise<void> {
    if (!this.canManage() || this.actionBusy()) return;
    this.actionBusy.set(true);
    this.actionError.set(null);
    try {
      await action();
    } catch (error) {
      this.actionError.set(toAppError(error).message);
    } finally {
      this.actionBusy.set(false);
    }
  }
}
