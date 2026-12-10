import { UiTextPipe } from '@core/localization/ui-text.pipe';
import { ChangeDetectionStrategy, Component, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { AuthService } from '@core/auth/auth.service';
import { browserFetch } from '@core/auth/browser-fetch';
import { OrganizationApi } from '@core/graphql/organization-api';
import { AcceptOrganizationInvitationDocument } from '@core/graphql/graphql';
import { LanguageSwitcherComponent } from '@core/localization/language-switcher.component';

@Component({
  selector: 'app-identity-link',
  imports: [UiTextPipe, FormsModule, RouterLink, LanguageSwitcherComponent],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <section class="workspace" style="max-width: 540px; margin: 3rem auto">
      <div class="ui-actions"><app-language-switcher /></div>
      <h1>{{ title | uiText }}</h1>
      @if (error()) {
        <p class="ui-alert" role="alert">{{ error() | uiText }}</p>
      }
      @if (message()) {
        <p class="ui-panel" role="status">{{ message() | uiText }}</p>
      }
      @if (mode === 'accept-invitation' && !auth.isAuthenticated()) {
        <p>{{ 'Sign in with the email address that received the invitation.' | uiText }}</p>
        <a class="ui-button" routerLink="/auth" [queryParams]="{ returnUrl: returnUrl }">{{
          'Sign in or register' | uiText
        }}</a>
      } @else if (mode === 'accept-invitation' && !auth.user()?.emailVerified) {
        <p>
          {{
            'Verify your email from the Organizations page, then reopen this invitation.' | uiText
          }}
        </p>
        <a class="ui-button" routerLink="/organizations">{{ 'Verify account' | uiText }}</a>
      } @else if (!done()) {
        <form class="ui-form" (ngSubmit)="submit()">
          @if (mode === 'forgot-password') {
            <p>{{ 'Enter your account email to receive a recovery link.' | uiText }}</p>
            <label class="ui-field"
              >{{ 'Email' | uiText
              }}<input
                class="ui-control"
                type="email"
                name="email"
                [(ngModel)]="email"
                required
                maxlength="255"
                autocomplete="email"
            /></label>
          }
          @if (mode === 'reset-password') {
            <label class="ui-field"
              >{{ 'New password' | uiText
              }}<input
                class="ui-control"
                type="password"
                name="password"
                [(ngModel)]="password"
                required
                minlength="8"
                maxlength="72"
                autocomplete="new-password"
            /></label>
            <label class="ui-field"
              >{{ 'Confirm password' | uiText
              }}<input
                class="ui-control"
                type="password"
                name="confirmation"
                [(ngModel)]="confirmation"
                required
                autocomplete="new-password"
            /></label>
          }
          @if (mode === 'verify-email') {
            <p>{{ 'Confirm that this email address belongs to you.' | uiText }}</p>
          }
          @if (mode === 'accept-invitation') {
            <p>{{ 'Accept the invitation for' | uiText }} {{ auth.user()?.email }}.</p>
          }
          <button class="ui-button" [disabled]="busy()">
            {{ (mode === 'forgot-password' ? 'Send recovery link' : 'Confirm') | uiText }}
          </button>
        </form>
      }
      <div class="ui-actions">
        <a routerLink="/auth">{{ 'Sign in' | uiText }}</a
        ><a routerLink="/organizations">{{ 'Organizations' | uiText }}</a>
      </div>
    </section>
  `,
})
export class IdentityLinkPage {
  protected readonly auth = inject(AuthService);
  private readonly api = inject(OrganizationApi);
  private readonly route = inject(ActivatedRoute);
  private readonly router = inject(Router);
  protected readonly mode = this.route.snapshot.routeConfig?.path ?? '';
  protected readonly title = (
    {
      'verify-email': 'Verify email',
      'forgot-password': 'Recover account',
      'reset-password': 'Reset password',
      'accept-invitation': 'Organization invitation',
    } as Record<string, string>
  )[this.mode];
  protected readonly returnUrl = this.router.url;
  private token = this.route.snapshot.queryParamMap.get('token');
  protected email = '';
  protected password = '';
  protected confirmation = '';
  protected readonly busy = signal(false);
  protected readonly error = signal('');
  protected readonly message = signal('');
  protected readonly done = signal(false);
  protected async submit(): Promise<void> {
    if (this.busy()) return;
    this.busy.set(true);
    this.error.set('');
    try {
      if (this.mode !== 'forgot-password' && !this.token)
        throw new Error('Missing link. Open the link from your email.');
      if (this.mode === 'accept-invitation') {
        await this.api.mutate(AcceptOrganizationInvitationDocument, { token: this.token! });
        this.message.set('Invitation accepted. Open Organizations to select your organization.');
      } else {
        if (this.mode === 'reset-password' && this.password !== this.confirmation)
          throw new Error('Passwords do not match');
        const endpoint = this.mode === 'forgot-password' ? 'request-password-reset' : this.mode;
        const response = await browserFetch('/auth/' + endpoint, {
          method: 'POST',
          credentials: 'include',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(
            this.mode === 'forgot-password'
              ? { email: this.email }
              : { token: this.token, password: this.password },
          ),
        });
        const body = await response.json();
        if (!response.ok)
          throw new Error(body.error ?? body.detail ?? 'Request failed. Try again later.');
        if (this.mode === 'verify-email') {
          await this.auth.loadSession();
          this.message.set(
            'Email verified. You can create an organization or accept an invitation.',
          );
        }
        if (this.mode === 'reset-password') {
          this.auth.clearSession();
          this.message.set('Password reset. Sign in with your new password.');
        }
        if (this.mode === 'forgot-password')
          this.message.set('If an eligible account exists, a recovery link has been sent.');
      }
      this.done.set(true);
      this.password = '';
      this.confirmation = '';
      this.token = null;
      await this.router.navigate([], { relativeTo: this.route, queryParams: {}, replaceUrl: true });
    } catch (e) {
      this.error.set(e instanceof Error ? e.message : 'Request failed');
    } finally {
      this.busy.set(false);
    }
  }
}
