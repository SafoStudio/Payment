import { UiTextPipe } from '@core/localization/ui-text.pipe';
import { ChangeDetectionStrategy, Component, DestroyRef, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Router, RouterLink } from '@angular/router';
import { AuthService } from '@core/auth/auth.service';
import { browserFetch } from '@core/auth/browser-fetch';
import { OrganizationContext } from '@core/organization/organization-context';
import { OrganizationApi } from '@core/graphql/organization-api';
import { CreateOrganizationDocument } from '@core/graphql/graphql';
import { identityRequests } from '@core/graphql/request-lifetime';

@Component({
  selector: 'app-organizations-directory',
  imports: [UiTextPipe, FormsModule, RouterLink],
  changeDetection: ChangeDetectionStrategy.OnPush,
  styles: ':host { display:block; min-inline-size:0; overflow-wrap:anywhere; }',
  template: `
    <section class="workspace">
      <header class="workspace__header">
        <h1 class="workspace__title">{{ 'Organizations' | uiText }}</h1>
        <button
          type="button"
          class="ui-button ui-button--secondary"
          (click)="context.refreshDirectory()"
        >
          {{ 'Refresh organizations' | uiText }}
        </button>
      </header>
      @if (error() || context.directoryError()) {
        <p class="ui-alert" role="alert">{{ error() || context.directoryError() | uiText }}</p>
      }
      @if (message()) {
        <p class="ui-panel" role="status">{{ message() | uiText }}</p>
      }
      @if (!auth.user()?.emailVerified) {
        <section class="ui-panel ui-section">
          <h2>{{ 'Verify your email' | uiText }}</h2>
          <p>
            {{
              'Verify your email before creating an organization or accepting an invitation.'
                | uiText
            }}
          </p>
          <div class="ui-actions">
            <button type="button" class="ui-button" [disabled]="busy()" (click)="verify()">
              {{ 'Send verification email' | uiText }}
            </button>
            <button
              type="button"
              class="ui-button ui-button--secondary"
              [disabled]="busy()"
              (click)="refreshIdentity()"
            >
              {{ 'Refresh account' | uiText }}
            </button>
          </div>
        </section>
      } @else {
        <form class="ui-panel ui-form" (ngSubmit)="create()">
          <h2>{{ 'Create organization' | uiText }}</h2>
          <label class="ui-field"
            >{{ 'Organization name' | uiText
            }}<input
              class="ui-control"
              name="name"
              required
              minlength="2"
              maxlength="160"
              [(ngModel)]="name"
          /></label>
          <button class="ui-button" [disabled]="busy() || name.trim().length < 2">
            {{ 'Create organization' | uiText }}
          </button>
        </form>
      }
      <section class="ui-section">
        <h2>{{ 'Your organizations' | uiText }}</h2>
        @for (view of context.organizations(); track view.organization.id) {
          <article class="ui-panel ui-section">
            <h3>{{ view.organization.name }}</h3>
            <p>
              {{ view.membership.role | uiText }} · {{ view.membership.status | uiText }} ·
              {{ view.organization.status | uiText }}
            </p>
            @if (view.membership.status === 'ACTIVE') {
              <a
                class="ui-button ui-button--secondary"
                [routerLink]="['/organizations', view.organization.id, 'sandbox', 'overview']"
                >{{ 'Open organization · SANDBOX' | uiText }}</a
              >
            }
          </article>
        } @empty {
          <p>
            {{
              'No organizations yet. Create one or accept an invitation sent to your email.'
                | uiText
            }}
          </p>
        }
      </section>
    </section>
  `,
})
export class OrganizationsDirectoryPage {
  protected readonly auth = inject(AuthService);
  protected readonly context = inject(OrganizationContext);
  private readonly api = inject(OrganizationApi);
  private readonly router = inject(Router);
  private readonly destroy = inject(DestroyRef);
  protected readonly busy = signal(false);
  protected readonly error = signal('');
  protected readonly message = signal('');
  protected name = '';

  constructor() {
    void this.context.refreshDirectory();
  }

  protected async create(): Promise<void> {
    const identity = identityRequests.capture();
    await this.run(async () => {
      const result = await this.api.mutate(CreateOrganizationDocument, { name: this.name });
      if (this.destroy.destroyed) return;
      this.name = '';
      await this.context.refreshDirectory();
      identityRequests.requireCurrent(identity);
      if (this.destroy.destroyed) return;
      await this.router.navigate([
        '/organizations',
        result.createOrganization.organization.id,
        'sandbox',
        'overview',
      ]);
    });
  }
  protected async verify(): Promise<void> {
    const identity = identityRequests.capture();
    await this.run(async () => {
      const response = await browserFetch('/auth/request-email-verification', {
        method: 'POST',
        credentials: 'include',
      });
      identityRequests.requireCurrent(identity);
      if (this.destroy.destroyed) return;
      if (!response.ok) throw new Error('Email delivery is unavailable. Please try later.');
      this.message.set('Verification link sent. Check your email, then refresh your account.');
    });
  }
  protected async refreshIdentity(): Promise<void> {
    await this.auth.loadSession();
    await this.context.refreshDirectory();
  }
  private async run(action: () => Promise<void>): Promise<void> {
    if (this.busy()) return;
    const identity = identityRequests.capture();
    this.busy.set(true);
    this.error.set('');
    this.message.set('');
    try {
      await action();
    } catch (error) {
      if (identityRequests.isCurrent(identity) && !this.destroy.destroyed)
        this.error.set(error instanceof Error ? error.message : 'Request failed');
    } finally {
      if (identityRequests.isCurrent(identity) && !this.destroy.destroyed) this.busy.set(false);
    }
  }
}
