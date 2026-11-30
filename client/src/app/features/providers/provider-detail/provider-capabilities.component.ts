import { ChangeDetectionStrategy, Component, input, output, signal } from '@angular/core';
import type { PaymentMethod } from '@core/graphql/graphql';
import { toAppError } from '@core/graphql/error-handler';
import { formatDate } from '@shared/utils/date';
import { providerDetailsApi, type Capability } from './provider-detail.api';

@Component({
  selector: 'app-provider-capabilities',
  templateUrl: './provider-capabilities.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ProviderCapabilitiesComponent {
  readonly providerId = input.required<string>();
  readonly capabilities = input.required<readonly Capability[]>();
  readonly canManage = input.required<boolean>();
  readonly changed = output<void>();

  protected readonly capFormOpen = signal(false);
  protected readonly editingCapabilityId = signal<string | null>(null);
  protected readonly capMethod = signal<PaymentMethod>('CARD');
  protected readonly capCurrency = signal('EUR');
  protected readonly capMin = signal('1.00');
  protected readonly capMax = signal('10000.00');
  protected readonly capEnabled = signal(true);
  protected readonly actionBusy = signal(false);
  protected readonly actionError = signal<string | null>(null);
  protected readonly methodOptions: readonly PaymentMethod[] = ['CARD', 'BANK_TRANSFER', 'WALLET'];
  protected readonly formatDate = formatDate;

  protected openCapabilityForm(capability?: Capability): void {
    if (this.actionBusy()) return;
    if (!capability && this.capFormOpen() && !this.editingCapabilityId()) {
      this.closeCapabilityForm();
      return;
    }
    this.actionError.set(null);
    this.editingCapabilityId.set(capability?.id ?? null);
    this.capMethod.set(capability?.method ?? 'CARD');
    this.capCurrency.set(capability?.currency ?? 'EUR');
    this.capMin.set(capability?.minAmount ?? '1.00');
    this.capMax.set(capability?.maxAmount ?? '10000.00');
    this.capEnabled.set(capability?.enabled ?? true);
    this.capFormOpen.set(true);
  }

  protected closeCapabilityForm(): void {
    if (this.actionBusy()) return;
    this.capFormOpen.set(false);
    this.editingCapabilityId.set(null);
    this.actionError.set(null);
  }

  protected async saveCapability(): Promise<void> {
    const id = this.editingCapabilityId();
    const input = {
      method: this.capMethod(),
      currency: this.capCurrency().trim().toUpperCase(),
      minAmount: this.capMin().trim(),
      maxAmount: this.capMax().trim(),
      enabled: this.capEnabled(),
    };
    await this.run(async () => {
      if (id) {
        await providerDetailsApi.updateCapability(id, input);
      } else {
        await providerDetailsApi.addCapability(this.providerId(), input);
      }
      this.capFormOpen.set(false);
      this.editingCapabilityId.set(null);
    });
  }

  protected async removeCapability(capability: Capability): Promise<void> {
    if (
      this.actionBusy() ||
      !confirm(`Remove capability ${capability.method}/${capability.currency}?`)
    )
      return;
    await this.run(() => providerDetailsApi.removeCapability(capability.id));
  }

  private async run(action: () => Promise<unknown>): Promise<void> {
    if (!this.canManage() || this.actionBusy()) return;
    this.actionBusy.set(true);
    this.actionError.set(null);
    try {
      await action();
      this.changed.emit();
    } catch (error) {
      this.actionError.set(toAppError(error).message);
    } finally {
      this.actionBusy.set(false);
    }
  }
}
