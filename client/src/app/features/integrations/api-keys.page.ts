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
  imports: [FormsModule],
  changeDetection: ChangeDetectionStrategy.OnPush,
  styleUrl: './integrations.scss',
  template: `
    <h2>Sandbox API keys</h2>
    <p>
      Create payments and request refunds from your integration. Keys belong to this organization.
    </p>
    <p>Use Authorization: Bearer with GET /api/v1/payments/:id or /api/v1/payments/:id/refunds.</p>
    <p>
      POST /api/v1/payments creates a payment. POST /api/v1/payments/:id/refunds requests a refund.
      Both require an Idempotency-Key header.
    </p>
    <p>
      Limit: 120 requests per minute per key. Refund requests require independent finance approval.
    </p>
    @if (error()) {
      <p role="alert">{{ error() }}</p>
    }
    @if (secret()) {
      <section aria-label="New API key">
        <h3>Save this secret now</h3>
        <p>It is shown once. Keep it on your server and out of browser code and logs.</p>
        <code data-testid="api-key-secret">{{ secret() }}</code>
        <button type="button" class="ui-button ui-button--secondary" (click)="secret.set('')">
          Dismiss secret
        </button>
      </section>
    }
    @if (context.can('org:api_key:write')) {
      <form (ngSubmit)="issue()">
        <label
          >Label
          <input
            class="ui-control"
            name="label"
            [(ngModel)]="label"
            maxlength="100"
            required
            [disabled]="busy()"
        /></label>
        <label
          >Expiry (UTC)
          <input
            type="datetime-local"
            class="ui-control"
            name="expires"
            [(ngModel)]="expires"
            required
            [disabled]="busy()"
        /></label>
        <label
          ><input type="checkbox" name="refunds" [(ngModel)]="refunds" [disabled]="busy()" />
          Include refund status</label
        >
        <label
          ><input type="checkbox" name="payments" [(ngModel)]="payments" [disabled]="busy()" />
          Create payments</label
        >
        <label
          ><input
            type="checkbox"
            name="requestRefunds"
            [(ngModel)]="requestRefunds"
            [disabled]="busy()"
          />
          Request refunds and cancel unreserved API requests (includes refund status)</label
        >
        <p>
          Payment status is always included. Rotation uses the expiry above and immediately revokes
          the previous key.
        </p>
        <button
          class="ui-button"
          type="submit"
          [disabled]="busy() || !label.trim() || !expires || !!secret()"
        >
          Issue key
        </button>
      </form>
    }
    <button
      type="button"
      class="ui-button ui-button--secondary"
      [disabled]="busy()"
      (click)="refresh()"
    >
      Refresh
    </button>
    @for (key of keys(); track key.id) {
      <section>
        <h3>{{ key.label }}</h3>
        <p>
          <code>{{ key.prefix }}</code> ·
          {{ key.revokedAt ? 'Revoked' : 'Expires ' + key.expiresAt }}
        </p>
        <p>Scopes: {{ key.scopes.join(', ') }} · Last used: {{ key.lastUsedAt ?? 'Never' }}</p>
        @if (!key.revokedAt && context.can('org:api_key:write')) {
          <button
            type="button"
            class="ui-button ui-button--secondary"
            [disabled]="busy() || !expires || !!secret()"
            (click)="rotate(key.id)"
          >
            Rotate
          </button>
          <button
            type="button"
            class="ui-button ui-button--secondary"
            [disabled]="busy()"
            (click)="revoke(key.id)"
          >
            Revoke
          </button>
        }
      </section>
    } @empty {
      <p role="status">{{ busy() ? 'Loading…' : 'No API keys.' }}</p>
    }
    @if (nextCursor()) {
      <button
        type="button"
        class="ui-button ui-button--secondary"
        [disabled]="busy()"
        (click)="more()"
      >
        Load older keys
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
        this.error.set(toErrorMessage(error, 'Не удалось выполнить операцию с API-ключом'));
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
