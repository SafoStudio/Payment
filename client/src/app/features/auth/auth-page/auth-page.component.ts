import { UiTextPipe } from '@core/localization/ui-text.pipe';
import { Component, inject, signal } from '@angular/core';
import { ActivatedRoute } from '@angular/router';
import { LanguageSwitcherComponent } from '@core/localization/language-switcher.component';
import { LoginFormComponent } from './login-form/login-form.component';
import { RegisterFormComponent } from './register-form/register-form.component';

export type AuthMode = 'login' | 'register';

@Component({
  selector: 'app-auth-page',
  imports: [UiTextPipe, LanguageSwitcherComponent, LoginFormComponent, RegisterFormComponent],
  templateUrl: './auth-page.component.html',
  styleUrl: './auth-page.component.scss',
})
export class AuthPageComponent {
  protected readonly passkeyRevoked =
    inject(ActivatedRoute).snapshot.queryParamMap.get('reason') === 'passkey-revoked';
  protected readonly mode = signal<AuthMode>('login');

  protected setMode(mode: AuthMode): void {
    this.mode.set(mode);
  }
}
