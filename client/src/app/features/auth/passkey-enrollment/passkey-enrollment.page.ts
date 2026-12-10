import { UiTextPipe } from '@core/localization/ui-text.pipe';
import { Component, inject, signal } from '@angular/core';
import { Router, RouterLink } from '@angular/router';
import { AuthService } from '@core/auth/auth.service';
import { toAppError } from '@core/graphql/error-handler';
import { ButtonComponent } from '@shared/ui/button/button.component';
import { LanguageSwitcherComponent } from '@core/localization/language-switcher.component';

@Component({
  selector: 'app-passkey-enrollment-page',
  imports: [UiTextPipe, ButtonComponent, RouterLink, LanguageSwitcherComponent],
  template: `
    <div class="enrollment">
      <div class="ui-actions"><app-language-switcher /></div>
      <h1>{{ 'Create a Passkey' | uiText }}</h1>
      <p>
        {{
          'Your account is ready. Create a passkey to sign in without a password next time.'
            | uiText
        }}
      </p>
      @if (error()) {
        <p class="error" role="alert">{{ error() | uiText }}</p>
      }
      @if (reauthenticationRequired()) {
        <a
          class="ui-button"
          routerLink="/auth"
          [queryParams]="{ returnUrl: '/passkey-enrollment' }"
        >
          {{ 'Sign in again' | uiText }}
        </a>
      }
      <app-button variant="primary" [fullWidth]="true" [loading]="loading()" (clicked)="enroll()">
        {{ 'Create Passkey' | uiText }}
      </app-button>
      <app-button variant="secondary" [fullWidth]="true" (clicked)="skip()">
        {{ 'Skip for now' | uiText }}
      </app-button>
    </div>
  `,
  styles: [
    `
      .enrollment {
        display: flex;
        flex-direction: column;
        gap: var(--space-md);
        max-width: 420px;
        margin: var(--space-2xl) auto;
        padding: var(--space-xl);
        background: var(--color-surface);
        border: 1px solid var(--color-border);
        border-radius: var(--radius-lg);
      }
      .error {
        color: var(--color-danger);
      }
    `,
  ],
})
export class PasskeyEnrollmentPage {
  private readonly auth: AuthService = inject(AuthService);
  private readonly router: Router = inject(Router);

  protected readonly loading = signal(false);
  protected readonly error = signal<string | null>(null);
  protected readonly reauthenticationRequired = signal(false);

  protected async enroll(): Promise<void> {
    if (this.loading()) return;
    this.loading.set(true);
    this.error.set(null);
    this.reauthenticationRequired.set(false);

    try {
      await this.auth.enrollPasskey();
      await this.router.navigate(['/organizations']);
    } catch (e) {
      const failure = toAppError(e);
      this.reauthenticationRequired.set(failure.code === 'RECENT_AUTH_REQUIRED');
      this.error.set(failure.message);
    } finally {
      this.loading.set(false);
    }
  }

  protected async skip(): Promise<void> {
    await this.router.navigate(['/organizations']);
  }
}
