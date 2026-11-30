import { ChangeDetectionStrategy, Component, output, signal, type OnInit } from '@angular/core';
import { toAppError } from '@core/graphql/error-handler';
import {
  CreateProviderDocument,
  ProviderAdapterKeysDocument,
  type ProviderType,
} from '@core/graphql/graphql';
import { mutate, queryFromNetwork } from '@core/graphql/request';

@Component({
  selector: 'app-provider-create-form',
  templateUrl: './provider-create-form.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ProviderCreateFormComponent implements OnInit {
  readonly saved = output<void>();
  readonly cancelled = output<void>();

  protected readonly types = [
    { value: 'CARD', label: 'Card' },
    { value: 'BANK_TRANSFER', label: 'Bank transfer' },
    { value: 'WALLET', label: 'Wallet' },
  ] as const;
  protected readonly newCode = signal('');
  protected readonly newName = signal('');
  protected readonly newType = signal<ProviderType>('CARD');
  protected readonly newConfig = signal('');
  protected readonly newAdapterKey = signal('');
  protected readonly adapterOptions = signal<readonly string[]>([]);
  protected readonly loadingAdapters = signal(true);
  protected readonly adapterError = signal<string | null>(null);
  protected readonly creating = signal(false);
  protected readonly createError = signal<string | null>(null);

  ngOnInit(): void {
    void this.loadAdapters();
  }

  protected async loadAdapters(): Promise<void> {
    this.loadingAdapters.set(true);
    this.adapterError.set(null);
    try {
      const { providerAdapterKeys } = await queryFromNetwork(ProviderAdapterKeysDocument, {});
      this.adapterOptions.set(providerAdapterKeys);
      this.newAdapterKey.set(providerAdapterKeys[0] ?? '');
      if (!providerAdapterKeys.length)
        this.adapterError.set('No provider adapters are registered.');
    } catch (error) {
      this.adapterError.set(toAppError(error).message);
    } finally {
      this.loadingAdapters.set(false);
    }
  }

  protected setType(value: string): void {
    const type = this.types.find((option) => option.value === value);
    if (type) this.newType.set(type.value);
  }

  protected async create(): Promise<void> {
    const adapterKey = this.newAdapterKey();
    if (this.creating() || this.loadingAdapters() || !this.adapterOptions().includes(adapterKey))
      return;
    const code = this.newCode().trim();
    const name = this.newName().trim();
    if (!code || !name) {
      this.createError.set('Code and name are required.');
      return;
    }

    this.creating.set(true);
    this.createError.set(null);
    try {
      await mutate(CreateProviderDocument, {
        input: {
          code,
          name,
          adapterKey,
          type: this.newType(),
          config: this.newConfig().trim() || null,
        },
      });
      this.saved.emit();
    } catch (error) {
      this.createError.set(toAppError(error).message);
    } finally {
      this.creating.set(false);
    }
  }
}
