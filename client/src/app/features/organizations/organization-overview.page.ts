import { UiTextPipe } from '@core/localization/ui-text.pipe';
import { ChangeDetectionStrategy, Component, inject } from '@angular/core';
import { OrganizationContext } from '@core/organization/organization-context';

@Component({
  imports: [UiTextPipe],
  selector: 'app-organization-overview',
  changeDetection: ChangeDetectionStrategy.OnPush,
  styles: ':host { display:block; min-inline-size:0; overflow-wrap:anywhere; }',
  template: `
    @if (context.view(); as view) {
      <section class="ui-section">
        <h2 class="ui-section-title">{{ 'Organization overview' | uiText }}</h2>
        <dl class="ui-panel ui-summary">
          <div>
            <dt>{{ 'Organization ID' | uiText }}</dt>
            <dd>{{ view.organization.id }}</dd>
          </div>
          <div>
            <dt>{{ 'Environment' | uiText }}</dt>
            <dd>SANDBOX</dd>
          </div>
          <div>
            <dt>{{ 'Your role' | uiText }}</dt>
            <dd>{{ view.membership.role | uiText }}</dd>
          </div>
          <div>
            <dt>{{ 'Organization status' | uiText }}</dt>
            <dd>{{ view.organization.status | uiText }}</dd>
          </div>
        </dl>
        <p>
          {{
            "Manage this organization's members and PSP connections using the sections above."
              | uiText
          }}
        </p>
      </section>
    }
  `,
})
export class OrganizationOverviewPage {
  protected readonly context = inject(OrganizationContext);
}
