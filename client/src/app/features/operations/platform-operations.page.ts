import { UiTextPipe } from '@core/localization/ui-text.pipe';
import { UiLanguageService } from '@core/localization/ui-language.service';
import { ChangeDetectionStrategy, Component, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { AuthService } from '@core/auth/auth.service';
import { OrganizationApi } from '@core/graphql/organization-api';
import {
  OperationalPaymentTimelineDocument,
  OrganizationSalesHoldDocument,
  SetOrganizationSalesHoldDocument,
  type OperationalPaymentTimelineQuery,
} from '@core/graphql/graphql';
import { toErrorMessage } from '@shared/utils/error';
import { SandboxDiagnosticsComponent } from './sandbox-diagnostics.component';

@Component({
  selector: 'app-platform-operations',
  imports: [UiTextPipe, FormsModule, SandboxDiagnosticsComponent],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <section class="workspace">
      <h1 class="workspace__title">{{ 'Payment operations · SANDBOX' | uiText }}</h1>
      @if (error()) {
        <p class="ui-alert" role="alert">{{ error() | uiText }}</p>
      }
      @if (canRead()) {
        <h2>{{ 'Payment timeline' | uiText }}</h2>
        <form class="ui-form" (ngSubmit)="lookup()">
          <label class="ui-field">
            {{ 'Payment ID' | uiText }}
            <input class="ui-control" name="payment" [(ngModel)]="paymentId" />
          </label>
          @if (auth.hasPermission('platform:case:read')) {
            <label class="ui-field">
              {{ 'Support grant ID' | uiText }}
              <input class="ui-control" name="grant" [(ngModel)]="supportGrantId" />
            </label>
          }
          <button class="ui-button" [disabled]="busy() || !paymentId.trim()">
            {{ 'Find payment' | uiText }}
          </button>
        </form>
        @if (timeline(); as payment) {
          <p>
            {{ payment.paymentId }} · {{ payment.state | uiText }} ·
            {{ payment.accountingStatus | uiText }}
          </p>
          @if (payment.reviewRequired) {
            <p role="status">{{ 'Review required' | uiText }}</p>
          }
          <div id="payment-provider-attempts">
            @for (attempt of payment.attempts; track attempt.number) {
              <h3>
                {{ 'Attempt' | uiText }} {{ attempt.number }} · {{ attempt.adapter }} ·
                {{ attempt.state | uiText }}
              </h3>
              <ul>
                @for (observation of attempt.observations; track $index) {
                  <li>
                    {{ observation.at }} · {{ observation.outcome }} ·
                    {{ (observation.accepted ? 'Accepted' : 'Quarantined') | uiText }}
                  </li>
                }
              </ul>
            }
          </div>
        }
      }
      @if (auth.hasPermission('platform:reconciliation:read')) {
        <app-sandbox-diagnostics
          [recordId]="timeline()?.paymentId"
          detailsLink="#payment-provider-attempts"
        />
      }
      @if (auth.hasPermission('platform:provider_account:manage')) {
        <h2>{{ 'Organization sales' | uiText }}</h2>
        <form class="ui-form" (ngSubmit)="loadHold()">
          <label class="ui-field">
            {{ 'Organization ID' | uiText }}
            <input
              class="ui-control"
              name="organization"
              [(ngModel)]="organizationId"
              (ngModelChange)="hold.set(null)"
            />
          </label>
          <button class="ui-button" [disabled]="busy() || !organizationId.trim()">
            {{ 'Check sales status' | uiText }}
          </button>
        </form>
        @if (hold() !== null) {
          <p role="status">
            {{ (hold() ? 'New sales paused' : 'Organization sales hold inactive') | uiText }}
          </p>
          <button
            type="button"
            class="ui-button ui-button--secondary"
            [disabled]="busy()"
            (click)="changeHold()"
          >
            {{ (hold() ? 'Release organization hold' : 'Pause new sales') | uiText }}
          </button>
        }
      }
    </section>
  `,
})
export class PlatformOperationsPage {
  private readonly locale = inject(UiLanguageService);
  protected readonly auth = inject(AuthService);
  private readonly api = inject(OrganizationApi);
  protected readonly busy = signal(false);
  protected readonly error = signal('');
  protected readonly hold = signal<boolean | null>(null);
  protected readonly timeline =
    signal<OperationalPaymentTimelineQuery['operationalPaymentTimeline']>(null);
  protected paymentId = '';
  protected supportGrantId = '';
  protected organizationId = '';

  protected canRead(): boolean {
    return this.auth.hasAnyPermission(['platform:reconciliation:read', 'platform:case:read']);
  }

  protected async lookup(): Promise<void> {
    const paymentId = this.paymentId.trim();
    const supportGrantId = this.supportGrantId.trim();
    this.timeline.set(null);
    await this.run(async () => {
      const result = await this.api.query(OperationalPaymentTimelineDocument, {
        paymentId,
        supportGrantId: supportGrantId || null,
      });
      if (paymentId !== this.paymentId.trim() || supportGrantId !== this.supportGrantId.trim())
        return;
      this.timeline.set(result.operationalPaymentTimeline ?? null);
      if (!result.operationalPaymentTimeline) this.error.set('Payment unavailable.');
    });
  }

  protected async loadHold(): Promise<void> {
    const organizationId = this.organizationId.trim();
    await this.run(async () => {
      this.hold.set(null);
      const result = await this.api.query(OrganizationSalesHoldDocument, { organizationId });
      if (organizationId === this.organizationId.trim())
        this.hold.set(result.organizationSalesHold);
    });
  }

  protected async changeHold(): Promise<void> {
    const organizationId = this.organizationId.trim();
    const previous = this.hold();
    if (
      previous === null ||
      !window.confirm(
        this.locale.translate(
          previous ? 'Release this sales hold?' : 'Pause new sales for this organization?',
        ),
      )
    )
      return;
    await this.run(async () => {
      this.hold.set(null);
      const result = await this.api.mutate(SetOrganizationSalesHoldDocument, {
        organizationId,
        held: !previous,
      });
      if (organizationId === this.organizationId.trim())
        this.hold.set(result.setOrganizationSalesHold);
    });
  }

  private async run(action: () => Promise<void>): Promise<void> {
    if (this.busy()) return;
    this.error.set('');
    this.busy.set(true);
    try {
      await action();
    } catch (failure) {
      this.error.set(toErrorMessage(failure, 'Operation unavailable'));
    } finally {
      this.busy.set(false);
    }
  }
}
