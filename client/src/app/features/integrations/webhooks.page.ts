import { UiTextPipe } from '@core/localization/ui-text.pipe';
import {
  ChangeDetectionStrategy,
  Component,
  DestroyRef,
  effect,
  inject,
  signal,
  untracked,
} from '@angular/core';
import { FormsModule } from '@angular/forms';
import { OrganizationContext } from '@core/organization/organization-context';
import { OrganizationApi } from '@core/graphql/organization-api';
import { StaleRequestError, type OrganizationScope } from '@core/graphql/request-lifetime';
import {
  MerchantWebhookEndpointsDocument,
  MerchantWebhookDeliveriesDocument,
  MerchantWebhookAttemptsDocument,
  CreateMerchantWebhookDocument,
  ConfigureMerchantWebhookDocument,
  RotateMerchantWebhookDocument,
  ReplayMerchantWebhookDocument,
  type MerchantWebhookEndpointFieldsFragment,
  type MerchantWebhookDeliveriesQuery,
  type MerchantWebhookAttemptsQuery,
} from '@core/graphql/graphql';
import { toErrorMessage } from '@shared/utils/error';

@Component({
  selector: 'app-merchant-webhooks',
  imports: [UiTextPipe, FormsModule],
  changeDetection: ChangeDetectionStrategy.OnPush,
  styleUrl: './integrations.scss',
  template: `
    <h2>{{ 'Sandbox webhooks' | uiText }}</h2>
    <p>
      {{
        'Receive signed payment and refund events on your server. Accept duplicate events by ID without repeating your business action.'
          | uiText
      }}
    </p>
    @if (error()) {
      <p role="alert">{{ error() | uiText }}</p>
    }
    @if (message()) {
      <p role="status">{{ message() | uiText }}</p>
    }
    @if (secret()) {
      <section [attr.aria-label]="'Webhook signing secret' | uiText">
        <h3>{{ 'Save the signing secret now' | uiText }}</h3>
        <p>
          {{ 'Shown once for' | uiText }} {{ secretEndpoint()
          }}{{ '. During rotation, accept both keys for in-flight deliveries.' | uiText }}
        </p>
        <code>{{ secret() }}</code>
        <button type="button" class="ui-button ui-button--secondary" (click)="secret.set('')">
          {{ 'Dismiss secret' | uiText }}
        </button>
      </section>
    }
    @if (context.can('org:webhook:write')) {
      <form (ngSubmit)="create()">
        <label
          >{{ 'Destination URL' | uiText }}
          <input
            name="url"
            class="ui-control"
            type="url"
            [(ngModel)]="url"
            required
            maxlength="2048"
            [disabled]="busy()"
            placeholder="https://merchant.example/events"
        /></label>
        <fieldset [disabled]="busy()">
          <legend>{{ 'Event subscriptions' | uiText }}</legend>
          @for (event of eventTypes; track event) {
            <label class="ui-field ui-field--checkbox"
              ><input
                class="ui-checkbox"
                type="checkbox"
                [name]="event"
                [ngModel]="subscriptions.includes(event)"
                (ngModelChange)="toggle(event, $event)"
              />
              {{ event }}</label
            >
          }
        </fieldset>
        <p>
          {{
            'Use a public HTTPS address on port 443. To change a destination, disable it and create a new endpoint.'
              | uiText
          }}
        </p>
        <button
          type="submit"
          class="ui-button"
          [disabled]="busy() || !url || !subscriptions.length || !!secret()"
        >
          {{ 'Create endpoint' | uiText }}
        </button>
      </form>
    }
    <button
      type="button"
      class="ui-button ui-button--secondary"
      [disabled]="busy()"
      (click)="refresh()"
    >
      {{ 'Refresh' | uiText }}
    </button>
    @for (endpoint of endpoints(); track endpoint.id) {
      <section>
        <h3>{{ endpoint.url }}</h3>
        <p>
          {{ (endpoint.enabled ? 'Enabled' : 'Disabled') | uiText }} {{ '· Signing key' | uiText }}
          {{ endpoint.signingVersion }} · {{ endpoint.subscriptions.join(', ') }}
        </p>
        @if (context.can('org:webhook:write')) {
          <button
            type="button"
            class="ui-button ui-button--secondary"
            [disabled]="busy()"
            (click)="configure(endpoint)"
          >
            {{ (endpoint.enabled ? 'Disable' : 'Enable') | uiText }}
          </button>
          <button
            type="button"
            class="ui-button ui-button--secondary"
            [disabled]="busy() || !!secret()"
            (click)="rotate(endpoint)"
          >
            {{ 'Rotate signing key' | uiText }}
          </button>
        }
      </section>
    } @empty {
      <p>{{ 'No webhook endpoints.' | uiText }}</p>
    }
    <h3>{{ 'Delivery history' | uiText }}</h3>
    <p>
      {{
        'Each endpoint retries independently, up to 8 attempts. A manual replay keeps the same event and delivery IDs. A disabled endpoint pauses pending deliveries.'
          | uiText
      }}
    </p>
    @for (delivery of deliveries(); track delivery.id) {
      <section>
        <p>
          {{ delivery.eventType }} · {{ delivery.state | uiText }} {{ '· Attempts' | uiText }}
          {{ delivery.attemptCount }} {{ '· Replays' | uiText }} {{ delivery.replayCount }}/5
        </p>
        <p>
          {{ 'Event' | uiText }} {{ delivery.eventId }} {{ '· Endpoint' | uiText }}
          {{ delivery.endpointId }}
        </p>
        <p>
          {{ delivery.lastStatus ?? 'No HTTP response' | uiText }}
          {{ delivery.lastErrorCode ?? '' }} {{ '· Next attempt' | uiText }}
          {{ delivery.nextAttemptAt }}
        </p>
        <button
          type="button"
          class="ui-button ui-button--secondary"
          [disabled]="busy()"
          (click)="inspect(delivery.id)"
        >
          {{ 'View attempts' | uiText }}
        </button>
        @if (
          context.can('org:webhook:write') &&
          (delivery.state === 'SUCCEEDED' || delivery.state === 'DEAD')
        ) {
          <button
            type="button"
            class="ui-button ui-button--secondary"
            [disabled]="busy() || delivery.replayCount >= 5"
            (click)="replay(delivery.id)"
          >
            {{ 'Replay this delivery' | uiText }}
          </button>
        }
      </section>
    } @empty {
      <p>{{ 'No deliveries yet. Subscriptions start with newly created events.' | uiText }}</p>
    }
    @if (nextCursor()) {
      <button
        type="button"
        class="ui-button ui-button--secondary"
        [disabled]="busy()"
        (click)="more()"
      >
        {{ 'Load older deliveries' | uiText }}
      </button>
    }
    @if (inspected()) {
      <h3>{{ 'Attempts for' | uiText }} {{ inspected() }}</h3>
      @for (attempt of attempts(); track attempt.id) {
        <p>
          {{ attempt.startedAt }} {{ '· Key' | uiText }} {{ attempt.signingVersion }} ·
          {{ attempt.outcome | uiText }} · {{ attempt.httpStatus ?? 'No response' | uiText }}
          {{ attempt.errorCode ?? '' }}
        </p>
      } @empty {
        <p>{{ 'No completed attempts.' | uiText }}</p>
      }
    }
  `,
})
export class WebhooksPage {
  protected readonly context = inject(OrganizationContext);
  private readonly api = inject(OrganizationApi);
  private readonly destroy = inject(DestroyRef);
  protected readonly endpoints = signal<MerchantWebhookEndpointFieldsFragment[]>([]);
  protected readonly deliveries = signal<
    MerchantWebhookDeliveriesQuery['merchantWebhookDeliveries']['items']
  >([]);
  protected readonly attempts = signal<MerchantWebhookAttemptsQuery['merchantWebhookAttempts']>([]);
  protected readonly nextCursor = signal<string | null>(null);
  protected readonly inspected = signal('');
  protected readonly secret = signal('');
  protected readonly secretEndpoint = signal('');
  protected readonly error = signal('');
  protected readonly message = signal('');
  protected readonly busy = signal(false);
  protected readonly eventTypes = [
    'payment.created',
    'payment.updated',
    'payment.captured',
    'payment.funded',
    'refund.requested',
    'refund.approved',
    'refund.updated',
    'refund.cancelled',
  ];
  protected url = '';
  protected subscriptions = ['payment.updated'];
  constructor() {
    effect(() => {
      const scope = this.context.scope();
      const view = this.context.view();
      this.endpoints.set([]);
      this.deliveries.set([]);
      this.attempts.set([]);
      this.nextCursor.set(null);
      this.inspected.set('');
      this.secret.set('');
      this.secretEndpoint.set('');
      this.error.set('');
      this.message.set('');
      this.busy.set(false);
      this.url = '';
      this.subscriptions = ['payment.updated'];
      if (scope && view) untracked(() => void this.refresh());
    });
    this.destroy.onDestroy(() => {
      this.secret.set('');
      this.secretEndpoint.set('');
    });
  }
  protected toggle(event: string, enabled: boolean): void {
    this.subscriptions = enabled
      ? [...new Set([...this.subscriptions, event])]
      : this.subscriptions.filter((item) => item !== event);
  }
  protected refresh(): Promise<void> {
    return this.run((scope) => this.load(scope));
  }
  protected more(): Promise<void> {
    const cursor = this.nextCursor();
    if (!cursor) return Promise.resolve();
    return this.run(async (scope) => {
      const result = await this.api.query(
        MerchantWebhookDeliveriesDocument,
        { after: cursor },
        scope,
      );
      if (!this.current(scope)) return;
      this.deliveries.update((rows) => [...rows, ...result.merchantWebhookDeliveries.items]);
      this.nextCursor.set(result.merchantWebhookDeliveries.nextCursor ?? null);
    });
  }
  protected create(): Promise<void> {
    return this.run(async (scope) => {
      const result = await this.api.mutate(
        CreateMerchantWebhookDocument,
        { url: this.url, subscriptions: this.subscriptions },
        scope,
      );
      if (!this.current(scope)) return;
      this.secret.set(result.createMerchantWebhook.secret);
      this.secretEndpoint.set(result.createMerchantWebhook.endpoint.id);
      await this.load(scope);
    });
  }
  protected configure(endpoint: MerchantWebhookEndpointFieldsFragment): Promise<void> {
    return this.run(async (scope) => {
      await this.api.mutate(
        ConfigureMerchantWebhookDocument,
        { id: endpoint.id, version: endpoint.version, enabled: !endpoint.enabled },
        scope,
      );
      if (this.current(scope)) await this.load(scope);
    });
  }
  protected rotate(endpoint: MerchantWebhookEndpointFieldsFragment): Promise<void> {
    return this.run(async (scope) => {
      const result = await this.api.mutate(
        RotateMerchantWebhookDocument,
        { id: endpoint.id, version: endpoint.version },
        scope,
      );
      if (!this.current(scope)) return;
      this.secret.set(result.rotateMerchantWebhook.secret);
      this.secretEndpoint.set(result.rotateMerchantWebhook.endpoint.id);
      await this.load(scope);
    });
  }
  protected inspect(deliveryId: string): Promise<void> {
    return this.run(async (scope) => {
      this.inspected.set(deliveryId);
      this.attempts.set([]);
      const result = await this.api.query(MerchantWebhookAttemptsDocument, { deliveryId }, scope);
      if (this.current(scope)) this.attempts.set(result.merchantWebhookAttempts);
    });
  }
  protected replay(deliveryId: string): Promise<void> {
    return this.run(async (scope) => {
      const result = await this.api.mutate(ReplayMerchantWebhookDocument, { deliveryId }, scope);
      if (!this.current(scope)) return;
      this.message.set(
        result.replayMerchantWebhook
          ? 'Replay queued. The receiver must deduplicate this event ID.'
          : 'Replay unavailable: check endpoint status, delivery state and replay limit.',
      );
      this.inspected.set('');
      this.attempts.set([]);
      await this.load(scope);
    });
  }
  private async load(scope: OrganizationScope): Promise<void> {
    const [endpoints, history] = await Promise.all([
      this.api.query(MerchantWebhookEndpointsDocument, {}, scope),
      this.api.query(MerchantWebhookDeliveriesDocument, {}, scope),
    ]);
    if (!this.current(scope)) return;
    this.endpoints.set(endpoints.merchantWebhookEndpoints);
    this.deliveries.set(history.merchantWebhookDeliveries.items);
    this.nextCursor.set(history.merchantWebhookDeliveries.nextCursor ?? null);
  }
  private current(scope: OrganizationScope): boolean {
    return !this.destroy.destroyed && this.context.isCurrent(scope);
  }
  private async run(action: (scope: OrganizationScope) => Promise<void>): Promise<void> {
    const scope = this.context.scope();
    if (!scope || this.busy()) return;
    this.busy.set(true);
    this.error.set('');
    this.message.set('');
    try {
      await action(scope);
    } catch (error) {
      if (
        this.current(scope) &&
        !(error instanceof StaleRequestError) &&
        !this.context.handleFailure(scope, error)
      )
        this.error.set(toErrorMessage(error, 'Webhook operation failed'));
    } finally {
      if (this.current(scope)) this.busy.set(false);
    }
  }
}
