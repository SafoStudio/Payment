import { UiTextPipe } from '@core/localization/ui-text.pipe';
import {
  ChangeDetectionStrategy,
  Component,
  DestroyRef,
  effect,
  inject,
  signal,
} from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute } from '@angular/router';
import { AuthService } from '@core/auth/auth.service';
import { OrganizationContext } from '@core/organization/organization-context';
import { OrganizationApi } from '@core/graphql/organization-api';
import { StaleRequestError } from '@core/graphql/request-lifetime';
import {
  type TreasuryResource,
  TreasuryEntriesDocument,
  RequestSettlementImportDocument,
  SettlementBatchesDocument,
  RequestPayoutDestinationDocument,
  RequestPayoutDocument,
  CancelPayoutDocument,
  ReviewPayoutDestinationDocument,
  ApprovePayoutDocument,
  ApproveSettlementReportDocument,
  ReviewReconciliationCaseDocument,
  PlaceTreasuryHoldDocument,
  ReleaseTreasuryHoldDocument,
  RequestTreasuryRecoveryDocument,
  ApproveTreasuryRecoveryDocument,
  type TreasuryEntriesQuery,
  type SettlementBatchesQuery,
} from '@core/graphql/graphql';
import { toErrorMessage } from '@shared/utils/error';
import { SandboxDiagnosticsComponent } from '../operations/sandbox-diagnostics.component';

type Entry = TreasuryEntriesQuery['treasuryEntries']['items'][number];
@Component({
  selector: 'app-treasury',
  imports: [UiTextPipe, FormsModule, SandboxDiagnosticsComponent],
  templateUrl: './treasury.page.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
  styles: `
    :host {
      display: block;
      min-inline-size: 0;
      overflow-wrap: anywhere;
    }

    table {
      inline-size: 100%;
      border-collapse: collapse;
    }

    td,
    th {
      padding: var(--space-sm);
      text-align: start;
      border-block-end: 1px solid var(--color-border);
    }

    form {
      display: flex;
      flex-wrap: wrap;
      align-items: flex-end;
      gap: var(--space-md);
      margin-block: var(--space-md);
    }

    form .ui-field {
      flex: 1 1 12rem;
    }

    :host > .ui-field {
      max-inline-size: 32rem;
    }

    .records {
      overflow-x: auto;
    }

    button {
      margin: var(--space-xs);
    }
  `,
})
export class TreasuryPage {
  protected readonly context = inject(OrganizationContext);
  protected readonly auth = inject(AuthService);
  private readonly api = inject(OrganizationApi);
  private readonly destroy = inject(DestroyRef);
  protected readonly platform = inject(ActivatedRoute).snapshot.data['platform'] === true;
  protected readonly resources: readonly TreasuryResource[] = this.platform
    ? ['DESTINATIONS', 'PAYOUTS', 'REPORTS', 'CASES', 'RECOVERIES', 'HOLDS', 'IMPORTS']
    : ['PAYOUTS', 'DESTINATIONS', 'CASES', 'RECOVERIES', 'HOLDS'];
  protected resource: TreasuryResource = 'PAYOUTS';
  protected readonly rows = signal<Entry[]>([]);
  protected readonly selected = signal<Entry | null>(null);
  protected readonly batches = signal<SettlementBatchesQuery['settlementBatches']>([]);
  protected readonly positions = signal<SettlementBatchesQuery['treasuryPosition']>([]);
  protected readonly busy = signal(false);
  protected readonly error = signal('');
  protected readonly message = signal('');
  protected readonly hasMore = signal(false);
  protected binding = '';
  protected destination = '';
  protected beneficiary = '';
  protected amount = '';
  protected currency = 'USD';
  protected reason = '';
  protected key: string = crypto.randomUUID();
  protected reportKey = crypto.randomUUID();
  private recoveryKey = crypto.randomUUID();
  private pendingPayoutSlot: string | null = null;
  protected verification = '';
  protected hash = '';
  protected refund = '';
  protected account = '';
  protected periodFrom = '1970-01-01T00:00:00Z';
  protected periodUntil = new Date().toISOString();
  protected organization = '';
  protected repair = false;
  private cursor: string | null = null;
  private generation = 0;
  constructor() {
    effect(() => {
      const identity = this.auth.user()?.id;
      const scope = this.context.scope();
      this.generation++;
      this.rows.set([]);
      this.selected.set(null);
      this.batches.set([]);
      this.positions.set([]);
      this.error.set('');
      this.message.set('');
      this.busy.set(false);
      this.cursor = null;
      this.hasMore.set(false);
      this.binding = '';
      this.account = '';
      this.periodFrom = '1970-01-01T00:00:00Z';
      this.periodUntil = new Date().toISOString();
      this.destination = '';
      this.beneficiary = '';
      this.amount = '';
      this.reason = '';
      this.refund = '';
      this.organization = '';
      this.verification = '';
      this.hash = '';
      this.pendingPayoutSlot =
        !this.platform && identity && scope
          ? JSON.stringify(['pending-payout', identity, scope.organizationId, scope.environment])
          : null;
      this.key =
        (this.pendingPayoutSlot && sessionStorage.getItem(this.pendingPayoutSlot)) ??
        crypto.randomUUID();
      this.reportKey = crypto.randomUUID();
      this.recoveryKey = crypto.randomUUID();
      if (identity && (this.platform || scope)) void this.load(false);
    });
    this.destroy.onDestroy(() => this.generation++);
  }
  protected async load(more: boolean): Promise<void> {
    const scope = this.platform ? undefined : (this.context.scope() ?? undefined);
    if (!this.platform && !scope) return;
    const generation = ++this.generation;
    this.busy.set(true);
    this.error.set('');
    try {
      const data = await this.api.query(
        TreasuryEntriesDocument,
        { resource: this.resource, after: more ? this.cursor : null },
        scope,
      );
      if (generation !== this.generation || this.destroy.destroyed) return;
      this.rows.set(
        more ? [...this.rows(), ...data.treasuryEntries.items] : data.treasuryEntries.items,
      );
      this.cursor = data.treasuryEntries.nextCursor ?? null;
      this.hasMore.set(data.treasuryEntries.hasMore);
      if (!more) {
        this.selected.set(null);
        this.batches.set([]);
        this.positions.set([]);
      }
    } catch (error) {
      if (generation === this.generation && !(error instanceof StaleRequestError))
        this.error.set(toErrorMessage(error, 'Unable to load treasury records'));
    } finally {
      if (generation === this.generation) this.busy.set(false);
    }
  }
  protected choose(row: Entry): void {
    this.selected.set(row);
    this.reason = '';
    this.verification = '';
    this.hash = '';
    this.batches.set([]);
    this.positions.set([]);
  }
  protected async act(action: string): Promise<void> {
    if (this.busy()) return;
    const scope = this.platform ? undefined : (this.context.scope() ?? undefined);
    if (!this.platform && !scope) return;
    const generation = this.generation;
    const row = this.selected();
    this.busy.set(true);
    this.error.set('');
    this.message.set('');
    try {
      switch (action) {
        case 'import':
          await this.api.mutate(RequestSettlementImportDocument, {
            accountId: this.account,
            from: this.periodFrom,
            until: this.periodUntil,
            reference: this.reportKey,
          });
          break;
        case 'destination':
          await this.api.mutate(
            RequestPayoutDestinationDocument,
            {
              bindingId: this.binding,
              beneficiaryReference: this.beneficiary,
              currency: this.currency,
            },
            scope,
          );
          break;
        case 'request':
          if (this.pendingPayoutSlot) sessionStorage.setItem(this.pendingPayoutSlot, this.key);
          await this.api.mutate(
            RequestPayoutDocument,
            {
              input: {
                bindingId: this.binding,
                destinationId: this.destination,
                amount: this.amount,
                currency: this.currency,
                requestReference: this.key,
                reason: this.reason,
              },
            },
            scope,
          );
          break;
        case 'recovery':
          await this.api.mutate(
            RequestTreasuryRecoveryDocument,
            {
              refundId: this.refund || null,
              repaymentBindingId: this.refund ? null : this.binding,
              repaymentAmount: this.refund ? null : this.amount,
              requestReference: this.recoveryKey,
              reason: this.reason,
            },
            scope,
          );
          break;
        case 'hold':
          await this.api.mutate(PlaceTreasuryHoldDocument, {
            organizationId: this.organization,
            bindingId: this.binding,
            amount: this.amount,
            currency: this.currency,
            reason: this.reason,
          });
          break;
        default:
          if (!row) throw new Error('Select a record');
          if (action === 'cancel')
            await this.api.mutate(CancelPayoutDocument, { id: row.id }, scope);
          else if (action === 'verify' || action === 'revoke')
            await this.api.mutate(ReviewPayoutDestinationDocument, {
              id: row.id,
              version: row.version,
              verificationReference: this.verification,
              revoke: action === 'revoke',
            });
          else if (action === 'approve')
            await this.api.mutate(ApprovePayoutDocument, { id: row.id, payloadHash: this.hash });
          else if (action === 'report')
            await this.api.mutate(ApproveSettlementReportDocument, { id: row.id });
          else if (action === 'review')
            await this.api.mutate(ReviewReconciliationCaseDocument, {
              id: row.id,
              version: row.version,
              reason: this.reason,
              repair: this.repair,
            });
          else if (action === 'release')
            await this.api.mutate(ReleaseTreasuryHoldDocument, { id: row.id, reason: this.reason });
          else if (action === 'approve-recovery')
            await this.api.mutate(ApproveTreasuryRecoveryDocument, { id: row.id });
          else if (action === 'batches') {
            const data = await this.api.query(SettlementBatchesDocument, { reportId: row.id });
            if (generation === this.generation) this.batches.set(data.settlementBatches);
            if (generation === this.generation) this.positions.set(data.treasuryPosition);
            return;
          }
      }
      if (generation !== this.generation || this.destroy.destroyed) return;
      this.message.set('Saved.');
      if (action === 'request') {
        if (this.pendingPayoutSlot) sessionStorage.removeItem(this.pendingPayoutSlot);
        this.key = crypto.randomUUID();
      }
      if (action === 'import') this.reportKey = crypto.randomUUID();
      if (action === 'recovery') this.recoveryKey = crypto.randomUUID();
      await this.load(false);
    } catch (error) {
      if (generation === this.generation && !(error instanceof StaleRequestError))
        this.error.set(toErrorMessage(error, 'Treasury command failed'));
    } finally {
      if (generation === this.generation) this.busy.set(false);
    }
  }
}
