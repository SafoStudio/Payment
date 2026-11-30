import { ChangeDetectionStrategy, Component, inject, signal, type OnInit } from '@angular/core';
import { AuthService } from '@core/auth/auth.service';
import {
  PasskeyCredentialsService,
  type PasskeyCredential,
} from '@core/auth/passkey-credentials.service';
import { toAppError } from '@core/graphql/error-handler';
import { formatDate } from '@shared/utils/date';

@Component({
  selector: 'app-passkeys-panel',
  templateUrl: './passkeys-panel.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class PasskeysPanelComponent implements OnInit {
  private readonly auth = inject(AuthService);
  private readonly api = inject(PasskeyCredentialsService);

  protected readonly passkeys = signal<readonly PasskeyCredential[]>([]);
  protected readonly passkeysLoading = signal(true);
  protected readonly passkeysError = signal<string | null>(null);
  protected readonly passkeyBusyId = signal<string | null>(null);
  protected readonly passkeyAddBusy = signal(false);
  protected readonly formatDate = formatDate;

  ngOnInit(): void {
    void this.loadPasskeys();
  }

  protected async loadPasskeys(): Promise<void> {
    this.passkeysLoading.set(true);
    this.passkeysError.set(null);
    try {
      this.passkeys.set(await this.api.list());
    } catch (error) {
      this.passkeysError.set(toAppError(error).message);
    } finally {
      this.passkeysLoading.set(false);
    }
  }

  protected async addPasskey(): Promise<void> {
    if (this.passkeyAddBusy() || this.passkeyBusyId()) return;
    this.passkeyAddBusy.set(true);
    this.passkeysError.set(null);
    try {
      await this.auth.enrollPasskey();
      await this.loadPasskeys();
    } catch (error) {
      this.passkeysError.set(toAppError(error).message);
    } finally {
      this.passkeyAddBusy.set(false);
    }
  }

  protected async revokePasskey(credentialId: string): Promise<void> {
    if (this.passkeyBusyId() || this.passkeyAddBusy()) return;
    if (!confirm('Revoke this passkey? It will stop working for signing in on this device.'))
      return;

    this.passkeyBusyId.set(credentialId);
    this.passkeysError.set(null);
    try {
      await this.api.remove(credentialId);
      await this.loadPasskeys();
    } catch (error) {
      this.passkeysError.set(toAppError(error).message);
    } finally {
      this.passkeyBusyId.set(null);
    }
  }
}
