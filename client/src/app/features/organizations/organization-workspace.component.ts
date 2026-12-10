import { ChangeDetectionStrategy, Component, DestroyRef, inject } from '@angular/core';
import { Router, RouterLink, RouterLinkActive, RouterOutlet } from '@angular/router';
import { OrganizationContext } from '@core/organization/organization-context';
import { StaleRequestError } from '@core/graphql/request-lifetime';

@Component({
  selector: 'app-organization-workspace',
  imports: [RouterLink, RouterLinkActive, RouterOutlet],
  changeDetection: ChangeDetectionStrategy.OnPush,
  styles: ':host { display:block; min-inline-size:0; overflow-wrap:anywhere; }',
  template: `
    @if (context.view(); as view) {
      <section class="workspace" aria-label="Organization workspace">
        <header class="workspace__header">
          <div>
            <h1 class="workspace__title">{{ view.organization.name }}</h1>
            <p>{{ view.membership.role }} · SANDBOX · {{ view.organization.status }}</p>
          </div>
          <button
            class="ui-button ui-button--secondary"
            type="button"
            [disabled]="context.loading()"
            (click)="refresh()"
          >
            Refresh access
          </button>
        </header>
        <nav class="ui-actions" aria-label="Organization navigation">
          @for (link of links; track link.path) {
            @if (context.can(link.permission)) {
              <a
                class="ui-button ui-button--secondary"
                [routerLink]="[link.path]"
                routerLinkActive="ui-button--active"
                ariaCurrentWhenActive="page"
                >{{ link.label }}</a
              >
            }
          }
        </nav>
        <router-outlet />
      </section>
    } @else {
      <p role="status">Resolving organization access…</p>
    }
  `,
})
export class OrganizationWorkspaceComponent {
  protected readonly context = inject(OrganizationContext);
  private readonly router = inject(Router);
  private readonly destroy = inject(DestroyRef);
  protected readonly links = [
    { path: 'overview', label: 'Overview', permission: 'org:organization:read' },
    { path: 'members', label: 'Members', permission: 'org:member:read' },
    {
      path: 'connections',
      label: 'PSP connections & routing',
      permission: 'org:provider_connection:read',
    },
    { path: 'api-keys', label: 'API keys', permission: 'org:api_key:read' },
    { path: 'webhooks', label: 'Webhooks', permission: 'org:webhook:read' },
    { path: 'payment-support', label: 'Payment support', permission: 'org:support_access:grant' },
    { path: 'accounts', label: 'Accounts', permission: 'org:ledger:read' },
    { path: 'payouts', label: 'Payouts & recovery', permission: 'org:payout:read' },
    { path: 'fees', label: 'Fee agreements', permission: 'org:fee:read' },
    { path: 'audit', label: 'Audit', permission: 'org:audit:read' },
    { path: 'notifications', label: 'Notifications', permission: 'org:notification:read' },
  ];
  protected async refresh(): Promise<void> {
    try {
      await this.context.refresh();
    } catch (error) {
      if (!(error instanceof StaleRequestError) && !this.destroy.destroyed && !this.context.scope())
        await this.router.navigate(['/forbidden']);
    }
  }
}
