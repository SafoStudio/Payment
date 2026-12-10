import { UiTextPipe } from '@core/localization/ui-text.pipe';
import { ChangeDetectionStrategy, Component, inject } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Router } from '@angular/router';
import { OrganizationContext } from './organization-context';

@Component({
  selector: 'app-organization-selector',
  imports: [UiTextPipe, FormsModule],
  changeDetection: ChangeDetectionStrategy.OnPush,
  styles: `
    :host {
      display: flex;
      align-items: end;
      flex-wrap: wrap;
      gap: var(--space-sm);
      min-inline-size: 0;
    }
    label {
      flex: 0 1 30rem;
      min-inline-size: 0;
      max-inline-size: 100%;
    }
    select {
      min-inline-size: 0;
      max-inline-size: 100%;
      text-overflow: ellipsis;
    }
  `,
  template: `
    <label class="ui-field"
      >{{ 'Organization' | uiText }}
      <select
        class="ui-control"
        [ngModel]="context.scope()?.organizationId ?? ''"
        (ngModelChange)="select($event)"
      >
        <option value="">{{ 'Choose an organization' | uiText }}</option>
        @for (view of context.organizations(); track view.organization.id) {
          <option [value]="view.organization.id" [disabled]="view.membership.status !== 'ACTIVE'">
            {{ view.organization.name }} · {{ view.membership.role | uiText }}
          </option>
        }
      </select>
    </label>
    @if (context.scope()) {
      <span class="ui-badge">SANDBOX</span>
    }
  `,
})
export class OrganizationSelectorComponent {
  protected readonly context = inject(OrganizationContext);
  private readonly router = inject(Router);
  protected async select(id: string): Promise<void> {
    await this.router.navigate(
      id ? ['/organizations', id, 'sandbox', 'overview'] : ['/organizations'],
    );
  }
}
