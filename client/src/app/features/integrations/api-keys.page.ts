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
  OrganizationApiKeysDocument,
  IssueOrganizationApiKeyDocument,
  RotateOrganizationApiKeyDocument,
  RevokeOrganizationApiKeyDocument,
  type OrganizationApiKeyFieldsFragment,
} from '@core/graphql/graphql';
import { toErrorMessage } from '@shared/utils/error';

@Component({
  selector: 'app-api-keys',
  imports: [UiTextPipe, FormsModule],
  changeDetection: ChangeDetectionStrategy.OnPush,
  styleUrl: './integrations.scss',
  template: `
    <h2>{{ 'Sandbox API keys' | uiText }}</h2>
    <p>
      {{
        'Create payments and request refunds from your integration. Keys belong to this organization.'
          | uiText
      }}
    </p>
    <p>
      {{
        'Use Authorization: Bearer with GET /api/v1/payments/:id or /api/v1/payments/:id/refunds.'
          | uiText
      }}
    </p>
    <p>
      {{
        'POST /api/v1/payments creates a payment. POST /api/v1/payments/:id/refunds requests a refund. Both require an Idempotency-Key header.'
          | uiText
      }}
    </p>
    <p>
      {{
        'Limit: 120 requests per minute per key. Refund requests require independent finance approval.'
          | uiText
      }}
    </p>
    @if (error()) {
      <p role="alert">{{ error() | uiText }}</p>
    }
    @if (secret()) {
      <section [attr.aria-label]="'New API key' | uiText">
        <h3>{{ 'Save this secret now' | uiText }}</h3>
        <p>
          {{
            'It is shown once. Keep it on your server and out of browser code and logs.' | uiText
          }}
        </p>
        <code data-testid="api-key-secret">{{ secret() }}</code>
        <button type="button" class="ui-button ui-button--secondary" (click)="secret.set('')">
          {{ 'Dismiss secret' | uiText }}
        </button>
      </section>
    }
    @if (context.can('org:api_key:write')) {
      <form (ngSubmit)="issue()">
        <label
          >{{ 'Label' | uiText }}
          <input
            class="ui-control"
            name="label"
            [(ngModel)]="label"
            maxlength="100"
            required
            [disabled]="busy()"
        /></label>
        <label
          >{{ 'Expiry (UTC)' | uiText }}
          <input
            type="datetime-local"
            class="ui-control"
            name="expires"
            [(ngModel)]="expires"
            required
            [disabled]="busy()"
        /></label>
        <label class="ui-field ui-field--checkbox"
          ><input
            class="ui-checkbox"
            type="checkbox"
            name="refunds"
            [(ngModel)]="refunds"
            [disabled]="busy()"
          />
          {{ 'Include refund status' | uiText }}</label
        >
        <label class="ui-field ui-field--checkbox"
          ><input
            class="ui-checkbox"
            type="checkbox"
            name="payments"
            [(ngModel)]="payments"
            [disabled]="busy()"
          />
          {{ 'Create payments' | uiText }}</label
        >
        <label class="ui-field ui-field--checkbox"
          ><input
            class="ui-checkbox"
            type="checkbox"
            name="requestRefunds"
            [(ngModel)]="requestRefunds"
            [disabled]="busy()"
          />
          {{
            'Request refunds and cancel unreserved API requests (includes refund status)' | uiText
          }}</label
        >
        <p>
          {{
            'Payment status is always included. Rotation uses the expiry above and immediately revokes the previous key.'
              | uiText
          }}
        </p>
        <button
          class="ui-button"
          type="submit"
          [disabled]="busy() || !label.trim() || !expires || !!secret()"
        >
          {{ 'Issue key' | uiText }}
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
    @for (key of keys(); track key.id) {
      <section>
        <h3>{{ key.label }}</h3>
        <p>
          <code>{{ key.prefix }}</code> ·
          {{ key.revokedAt ? ('Revoked' | uiText) : ('Expires' | uiText) + ' ' + key.expiresAt }}
        </p>
        <p>
          {{ 'Scopes:' | uiText }} {{ key.scopes.join(', ') }} {{ '· Last used:' | uiText }}
          {{ key.lastUsedAt ?? 'Never' | uiText }}
        </p>
        @if (!key.revokedAt && context.can('org:api_key:write')) {
          <button
            type="button"
            class="ui-button ui-button--secondary"
            [disabled]="busy() || !expires || !!secret()"
            (click)="rotate(key.id)"
          >
            {{ 'Rotate' | uiText }}
          </button>
          <button
            type="button"
            class="ui-button ui-button--secondary"
            [disabled]="busy()"
            (click)="revoke(key.id)"
          >
            {{ 'Revoke' | uiText }}
          </button>
        }
      </section>
    } @empty {
      <p role="status">{{ (busy() ? 'Loading…' : 'No API keys.') | uiText }}</p>
    }
    @if (nextCursor()) {
      <button
        type="button"
        class="ui-button ui-button--secondary"
        [disabled]="busy()"
        (click)="more()"
      >
        {{ 'Load older keys' | uiText }}
      </button>
    }
  `,
})
export class ApiKeysPage {
  protected readonly context = inject(OrganizationContext);
  private readonly api = inject(OrganizationApi);
  private readonly destroy = inject(DestroyRef);
  protected readonly keys = signal<OrganizationApiKeyFieldsFragment[]>([]);
  protected readonly nextCursor = signal<string | null>(null);
  protected readonly secret = signal('');
  protected readonly error = signal('');
  protected readonly busy = signal(false);
  protected label = '';
  protected expires = this.defaultExpiry();
  protected refunds = false;
  protected payments = false;
  protected requestRefunds = false;

  constructor() {
    effect(() => {
      const scope = this.context.scope();
      const view = this.context.view();
      this.keys.set([]);
      this.nextCursor.set(null);
      this.secret.set('');
      this.error.set('');
      this.busy.set(false);
      this.label = '';
      this.refunds = false;
      this.payments = false;
      this.requestRefunds = false;
      this.expires = this.defaultExpiry();
      if (scope && view) untracked(() => void this.refresh());
    });
    this.destroy.onDestroy(() => this.secret.set(''));
  }

  protected refresh(): Promise<void> {
    return this.run((scope) => this.load(scope));
  }
  protected more(): Promise<void> {
    const cursor = this.nextCursor();
    if (!cursor) return Promise.resolve();
    return this.run(async (scope) => {
      const result = await this.api.query(OrganizationApiKeysDocument, { after: cursor }, scope);
      if (!this.current(scope)) return;
      this.keys.update((rows) => [...rows, ...result.organizationApiKeys.items]);
      this.nextCursor.set(result.organizationApiKeys.nextCursor ?? null);
    });
  }
  protected issue(): Promise<void> {
    return this.run(async (scope) => {
      const result = await this.api.mutate(
        IssueOrganizationApiKeyDocument,
        {
          label: this.label.trim(),
          scopes: [
            'org:payment:read',
            ...(this.refunds || this.requestRefunds ? ['org:refund:read'] : []),
            ...(this.payments ? ['org:payment:create'] : []),
            ...(this.requestRefunds ? ['org:refund:request'] : []),
          ],
          expiresAt: this.expiry(),
        },
        scope,
      );
      if (!this.current(scope)) return;
      this.secret.set(result.issueOrganizationApiKey.secret);
      await this.load(scope);
    });
  }
  protected rotate(id: string): Promise<void> {
    return this.run(async (scope) => {
      const result = await this.api.mutate(
        RotateOrganizationApiKeyDocument,
        { id, expiresAt: this.expiry() },
        scope,
      );
      if (!this.current(scope)) return;
      this.secret.set(result.rotateOrganizationApiKey.secret);
      await this.load(scope);
    });
  }
  protected revoke(id: string): Promise<void> {
    return this.run(async (scope) => {
      await this.api.mutate(RevokeOrganizationApiKeyDocument, { id }, scope);
      if (!this.current(scope)) return;
      this.secret.set('');
      await this.load(scope);
    });
  }
  private async load(scope: OrganizationScope): Promise<void> {
    const result = await this.api.query(OrganizationApiKeysDocument, {}, scope);
    if (this.current(scope)) {
      this.keys.set(result.organizationApiKeys.items);
      this.nextCursor.set(result.organizationApiKeys.nextCursor ?? null);
    }
  }
  private async run(action: (scope: OrganizationScope) => Promise<void>): Promise<void> {
    const scope = this.context.scope();
    if (!scope || this.busy()) return;
    this.busy.set(true);
    this.error.set('');
    try {
      await action(scope);
    } catch (error) {
      if (
        this.current(scope) &&
        !(error instanceof StaleRequestError) &&
        !this.context.handleFailure(scope, error)
      )
        this.error.set(toErrorMessage(error, 'API key operation failed'));
    } finally {
      if (this.current(scope)) this.busy.set(false);
    }
  }
  private current(scope: OrganizationScope): boolean {
    return !this.destroy.destroyed && this.context.isCurrent(scope);
  }
  private defaultExpiry(): string {
    return new Date(Date.now() + 90 * 86400000).toISOString().slice(0, 16);
  }
  private expiry(): string {
    return new Date(this.expires + 'Z').toISOString();
  }
}
