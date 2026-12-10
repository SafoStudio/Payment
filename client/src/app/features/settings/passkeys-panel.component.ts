import { UiTextPipe } from '@core/localization/ui-text.pipe';
import { UiLanguageService } from '@core/localization/ui-language.service';
import { ChangeDetectionStrategy, Component, inject, signal, type OnInit } from '@angular/core';
import { Router, RouterLink } from '@angular/router';
import { AuthService } from '@core/auth/auth.service';
import {
  PasskeyCredentialsService,
  type PasskeyCredential,
} from '@core/auth/passkey-credentials.service';
import { toAppError } from '@core/graphql/error-handler';
import { UiDatePipe } from '@core/localization/ui-date.pipe';

@Component({
  selector: 'app-passkeys-panel',
  imports: [UiDatePipe, UiTextPipe, RouterLink],
  templateUrl: './passkeys-panel.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class PasskeysPanelComponent implements OnInit {
  private readonly locale = inject(UiLanguageService);
  private readonly auth = inject(AuthService);
  private readonly api = inject(PasskeyCredentialsService);
  private readonly router = inject(Router);

  protected readonly passkeys = signal<readonly PasskeyCredential[]>([]);
  protected readonly passkeysLoading = signal(true);
  protected readonly passkeysError = signal<string | null>(null);
  protected readonly passkeyBusyId = signal<string | null>(null);
  protected readonly passkeyAddBusy = signal(false);
  protected readonly reauthenticationRequired = signal(false);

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
    this.reauthenticationRequired.set(false);
    try {
      await this.auth.enrollPasskey();
      await this.loadPasskeys();
    } catch (error) {
      this.showChangeError(error);
    } finally {
      this.passkeyAddBusy.set(false);
    }
  }

  protected async revokePasskey(credentialId: string): Promise<void> {
    if (this.passkeyBusyId() || this.passkeyAddBusy()) return;
    if (
      !confirm(
        this.locale.translate(
          'Revoke this passkey? It will stop working for signing in on this device.',
        ),
      )
    )
      return;

    this.passkeyBusyId.set(credentialId);
    this.passkeysError.set(null);
    this.reauthenticationRequired.set(false);
    try {
      await this.api.remove(credentialId);
      this.auth.clearSession();
      await this.router.navigate(['/auth'], {
        queryParams: { returnUrl: '/settings', reason: 'passkey-revoked' },
      });
    } catch (error) {
      this.showChangeError(error);
    } finally {
      this.passkeyBusyId.set(null);
    }
  }

  private showChangeError(error: unknown): void {
    const changeError = toAppError(error);
    this.reauthenticationRequired.set(changeError.code === 'RECENT_AUTH_REQUIRED');
    this.passkeysError.set(changeError.message);
  }
}
