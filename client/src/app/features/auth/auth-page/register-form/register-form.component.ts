import { UiTextPipe } from '@core/localization/ui-text.pipe';
import { Component, inject, signal } from '@angular/core';
import { ActivatedRoute, Router } from '@angular/router';
import { AuthService } from '@core/auth/auth.service';
import { browserFetch } from '@core/auth/browser-fetch';
import { ButtonComponent } from '@shared/ui/button/button.component';
import { InputComponent } from '@shared/ui/input/input.component';
import { FormFieldComponent } from '@shared/ui/form-field/form-field.component';
import { toErrorMessage } from '@shared/utils/error';
import { identityRequests } from '@core/graphql/request-lifetime';

interface RegisterResponse {
  userId: string;
  email: string;
}

@Component({
  selector: 'app-register-form',
  imports: [UiTextPipe, ButtonComponent, InputComponent, FormFieldComponent],
  templateUrl: './register-form.component.html',
})
export class RegisterFormComponent {
  private readonly auth: AuthService = inject(AuthService);
  private readonly router: Router = inject(Router);

  private readonly route = inject(ActivatedRoute);
  private destination(): string {
    const url = this.route.snapshot.queryParamMap.get('returnUrl');
    return url?.startsWith('/') && !url.startsWith('//') ? url : '/organizations';
  }

  protected readonly email = signal('');
  protected readonly firstName = signal('');
  protected readonly lastName = signal('');
  protected readonly password = signal('');
  protected readonly loading = signal(false);
  protected readonly error = signal<string | null>(null);

  protected onEmailChange(v: string): void {
    this.email.set(v);
  }
  protected onFirstNameChange(v: string): void {
    this.firstName.set(v);
  }
  protected onLastNameChange(v: string): void {
    this.lastName.set(v);
  }
  protected onPasswordChange(v: string): void {
    this.password.set(v);
  }

  protected async onSubmit(event: Event): Promise<void> {
    event.preventDefault();
    if (this.loading()) return;

    this.loading.set(true);
    this.error.set(null);
    this.auth.clearSession();
    const identity = identityRequests.capture();

    try {
      const response = await browserFetch('/auth/register', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'include',
        signal: identity,
        body: JSON.stringify({
          email: this.email(),
          firstName: this.firstName(),
          lastName: this.lastName(),
          password: this.password(),
        }),
      });

      if (!response.ok) {
        const body = await response.json().catch(() => ({}));
        const message = typeof body?.error === 'string' ? body.error : 'Registration failed';
        throw new Error(message);
      }

      (await response.json()) as RegisterResponse;

      identityRequests.requireCurrent(identity);
      await this.auth.completeLogin(identity);

      await this.router.navigateByUrl(this.destination());
    } catch (e) {
      this.error.set(toErrorMessage(e, 'Registration failed'));
    } finally {
      this.loading.set(false);
    }
  }
}
