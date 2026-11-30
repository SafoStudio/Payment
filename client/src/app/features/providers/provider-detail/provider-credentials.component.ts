import {
  ChangeDetectionStrategy,
  Component,
  input,
  output,
  signal,
  type OnInit,
} from '@angular/core';
import type { ProviderCredentialKey } from '@core/graphql/graphql';
import { toAppError } from '@core/graphql/error-handler';
import { formatDate } from '@shared/utils/date';
import { providerDetailsApi } from './provider-detail.api';

@Component({
  selector: 'app-provider-credentials',
  templateUrl: './provider-credentials.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ProviderCredentialsComponent implements OnInit {
  readonly providerId = input.required<string>();
  readonly changed = output<void>();

  protected readonly credentials = signal<readonly ProviderCredentialKey[]>([]);
  protected readonly loading = signal(true);
  protected readonly actionBusy = signal(false);
  protected readonly actionError = signal<string | null>(null);
  protected readonly newCredentialKey = signal('');
  protected readonly newCredentialValue = signal('');
  protected readonly rotatingKey = signal<string | null>(null);
  protected readonly rotateValue = signal('');
  protected readonly formatDate = formatDate;

  ngOnInit(): void {
    void this.load();
  }

  protected startRotate(key: string): void {
    if (this.actionBusy()) return;
    this.rotatingKey.set(key);
    this.rotateValue.set('');
    this.actionError.set(null);
  }

  protected cancelRotate(): void {
    if (this.actionBusy()) return;
    this.rotatingKey.set(null);
    this.rotateValue.set('');
  }

  protected async setCredential(): Promise<void> {
    const key = this.newCredentialKey().trim();
    const value = this.newCredentialValue();
    if (!key || !value) return;
    await this.run(async () => {
      await providerDetailsApi.setCredential(this.providerId(), key, value);
      this.newCredentialKey.set('');
      this.newCredentialValue.set('');
    });
  }

  protected async rotateCredential(): Promise<void> {
    const key = this.rotatingKey();
    const value = this.rotateValue();
    if (!key || !value) return;
    await this.run(async () => {
      await providerDetailsApi.rotateCredential(this.providerId(), key, value);
      this.rotatingKey.set(null);
      this.rotateValue.set('');
    });
  }

  private async load(): Promise<void> {
    try {
      this.credentials.set(await providerDetailsApi.credentials(this.providerId()));
    } catch (error) {
      this.actionError.set(toAppError(error).message);
    } finally {
      this.loading.set(false);
    }
  }

  private async run(action: () => Promise<void>): Promise<void> {
    if (this.actionBusy()) return;
    this.actionBusy.set(true);
    this.actionError.set(null);
    try {
      await action();
      await this.load();
      this.changed.emit();
    } catch (error) {
      this.actionError.set(toAppError(error).message);
    } finally {
      this.actionBusy.set(false);
    }
  }
}
