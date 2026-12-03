import { ChangeDetectionStrategy, Component, inject } from '@angular/core';
import { OrganizationContext } from '@core/organization/organization-context';

@Component({
  selector: 'app-organization-overview',
  changeDetection: ChangeDetectionStrategy.OnPush,
  styles: ':host { display:block; min-inline-size:0; overflow-wrap:anywhere; }',
  template: `
    @if (context.view(); as view) {
      <section class="ui-section">
        <h2 class="ui-section-title">Organization overview</h2>
        <dl class="ui-panel ui-summary">
          <div>
            <dt>Organization ID</dt>
            <dd>{{ view.organization.id }}</dd>
          </div>
          <div>
            <dt>Environment</dt>
            <dd>SANDBOX</dd>
          </div>
          <div>
            <dt>Your role</dt>
            <dd>{{ view.membership.role }}</dd>
          </div>
          <div>
            <dt>Organization status</dt>
            <dd>{{ view.organization.status }}</dd>
          </div>
        </dl>
        <p>Manage this organization's members and PSP connections using the sections above.</p>
      </section>
    }
  `,
})
export class OrganizationOverviewPage {
  protected readonly context = inject(OrganizationContext);
}
