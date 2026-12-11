import {
  ChangeDetectionStrategy,
  Component,
  effect,
  inject,
  input,
  signal,
  type OnInit,
} from '@angular/core';
import { FormsModule } from '@angular/forms';
import {
  DiagnoseSandboxOperationDocument,
  SandboxDiagnosticsAvailableDocument,
  type DiagnoseSandboxOperationMutation,
  type SandboxDiagnosticSubject,
} from '@core/graphql/graphql';
import { OrganizationApi } from '@core/graphql/organization-api';
import { UiTextPipe } from '@core/localization/ui-text.pipe';
import { UiDatePipe } from '@core/localization/ui-date.pipe';

type Diagnosis = DiagnoseSandboxOperationMutation['diagnoseSandboxOperation'];

@Component({
  selector: 'app-sandbox-diagnostics',
  imports: [FormsModule, UiDatePipe, UiTextPipe],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    @if (available()) {
      <h2>{{ 'AI diagnosis' | uiText }}</h2>
      @if (recordId()) {
        <button type="button" class="ui-button" [disabled]="busy()" (click)="diagnose()">
          {{ (busy() ? 'Analyzing…' : 'Diagnose this record') | uiText }}
        </button>
      } @else {
        <form class="ui-form" (ngSubmit)="diagnose()">
          <label class="ui-field">
            {{ 'Record type' | uiText }}
            <select
              class="ui-control"
              name="diagnosticSubject"
              [(ngModel)]="subject"
              (ngModelChange)="clear()"
            >
              <option value="PAYMENT">{{ 'Payment' | uiText }}</option>
              <option value="RECONCILIATION_CASE">{{ 'Reconciliation case' | uiText }}</option>
            </select>
          </label>
          <label class="ui-field">
            {{ (subject === 'PAYMENT' ? 'Payment ID' : 'Reconciliation case ID') | uiText }}
            <input
              class="ui-control"
              name="diagnosticSubjectId"
              [(ngModel)]="subjectId"
              (ngModelChange)="clear()"
            />
          </label>
          <button class="ui-button" [disabled]="busy() || !subjectId.trim()">
            {{ (busy() ? 'Analyzing…' : 'Request diagnosis') | uiText }}
          </button>
        </form>
      }
      @if (message()) {
        <p role="status">{{ message() | uiText }}</p>
      }
      @if (result(); as diagnosis) {
        @if (diagnosis.finding; as finding) {
          <p>{{ findings[finding] | uiText }}</p>
        }
        @if (diagnosis.proposal; as proposal) {
          <p>{{ proposals[proposal] | uiText }}</p>
          @if (recordId() && detailsLink()) {
            <a [href]="detailsLink()">{{ 'Open record details' | uiText }}</a>
          }
        }
        @if (diagnosis.source === 'RULES') {
          <p>{{ 'Recommendation based on verified facts and rules.' | uiText }}</p>
        } @else if (diagnosis.source === 'MODEL') {
          <p>{{ 'Recommendation selected by the local model.' | uiText }}</p>
        }
        @if (diagnosis.evidence; as evidence) {
          <details class="ui-panel">
            <summary>{{ 'Recorded evidence' | uiText }}</summary>
            <p>
              {{ evidence.state | uiText }} · {{ evidence.accountingStatus | uiText }}
              {{ evidence.errorCode | uiText }} {{ evidence.category | uiText }}
              {{ evidence.code | uiText }} {{ evidence.severity | uiText }}
            </p>
            @if (evidence.reviewRequired) {
              <p>{{ 'Review required' | uiText }}</p>
            }
            @if (evidence.settlement; as settlement) {
              <p>{{ 'Settlement report' | uiText }} · {{ settlement.reportState | uiText }}</p>
              @if (settlement.localAmount) {
                <p>
                  {{ 'Local operation amount' | uiText }} · {{ settlement.localAmount }}
                  {{ settlement.localCurrency }}
                </p>
              }
              @if (settlement.reportedAmount) {
                <p>
                  {{ 'Amount in the provider report' | uiText }} · {{ settlement.reportedAmount }}
                  {{ settlement.reportedCurrency }}
                </p>
              }
            }
            @if (evidence.capturePosted === true) {
              <p>{{ 'Capture journal posted.' | uiText }}</p>
            } @else if (evidence.capturePosted === false) {
              <p>{{ 'Capture journal absent.' | uiText }}</p>
            }
            @for (attempt of evidence.attempts; track attempt.number) {
              <p>
                {{ 'Attempt' | uiText }} {{ attempt.number }} · {{ attempt.state | uiText }}
                {{ attempt.action | uiText }}
              </p>
              @if (attempt.observations.length) {
                <ul>
                  @for (observation of attempt.observations; track $index) {
                    <li>
                      {{ observation.at | uiDate }} · {{ observation.outcome | uiText }}
                      {{ observation.errorCode | uiText }}
                    </li>
                  }
                </ul>
              }
            }
          </details>
        }
        @if (diagnosis.runId) {
          <p>{{ 'Diagnostic run ID' | uiText }} · {{ diagnosis.runId }}</p>
        }
      }
    }
  `,
})
export class SandboxDiagnosticsComponent implements OnInit {
  readonly recordId = input<string | null>();
  readonly recordSubject = input<SandboxDiagnosticSubject>('PAYMENT');
  readonly detailsLink = input<string>();
  private readonly api = inject(OrganizationApi);
  protected readonly available = signal(false);
  protected readonly busy = signal(false);
  protected readonly result = signal<Diagnosis | null>(null);
  protected readonly message = signal('');
  private inputVersion = 0;
  protected subject: SandboxDiagnosticSubject = 'PAYMENT';
  protected subjectId = '';
  protected readonly findings: Record<NonNullable<Diagnosis['finding']>, string> = {
    UNCONFIRMED_TIMEOUT: 'A provider call timed out and the payment outcome remains unconfirmed.',
    EXPIRED_CHECKOUT: 'The provider confirmed that the checkout expired.',
    CAPTURE_NOT_POSTED: 'The payment succeeded at the provider. Its capture journal is missing.',
    RECONCILIATION_GAP: 'The reconciliation case is open for review.',
    REVIEW_REQUIRED: 'Review the recorded state and provider evidence.',
  };
  protected readonly proposals: Record<NonNullable<Diagnosis['proposal']>, string> = {
    CHECK_EXISTING_ATTEMPT:
      'The payment is awaiting a provider outcome. Inspect the existing provider attempt before taking action.',
    REVIEW_ACCOUNTING:
      'The evidence indicates a posting or settlement issue. Compare the ledger and the settlement evidence.',
    WAIT_FOR_CUSTOMER:
      'The provider requires a customer step. Check whether the customer completed it.',
    REVIEW_EVIDENCE:
      'Review the recorded evidence and the current state before deciding what to do.',
  };

  private readonly failures: Record<Exclude<Diagnosis['outcome'], 'PROPOSED'>, string> = {
    BUSY: 'Another diagnosis is running. Try again shortly.',
    UNAVAILABLE: 'The selected record is unavailable.',
    MODEL_UNAVAILABLE: 'The local model is unavailable.',
    INVALID_MODEL_RESPONSE: 'The local model returned an invalid recommendation.',
    STALE_EVIDENCE: 'The evidence changed during diagnosis. Request a fresh diagnosis.',
  };

  constructor() {
    effect(() => {
      this.recordId();
      this.recordSubject();
      this.clear();
    });
  }

  ngOnInit(): void {
    void this.loadAvailability();
  }

  private async loadAvailability(): Promise<void> {
    try {
      const result = await this.api.query(SandboxDiagnosticsAvailableDocument, {});
      this.available.set(result.sandboxDiagnosticsAvailable);
    } catch {
      this.available.set(false);
    }
  }

  protected clear(): void {
    this.inputVersion++;
    this.result.set(null);
    this.message.set('');
  }

  protected async diagnose(): Promise<void> {
    const recordId = this.recordId();
    const subjectId = recordId ?? this.subjectId.trim();
    const subject = recordId ? this.recordSubject() : this.subject;
    if (!this.available() || this.busy() || !subjectId) return;
    this.clear();
    const version = this.inputVersion;
    this.busy.set(true);
    try {
      const response = await this.api.mutate(DiagnoseSandboxOperationDocument, {
        subject,
        subjectId,
      });
      if (this.inputVersion !== version || this.recordId() !== recordId) return;
      const diagnosis = response.diagnoseSandboxOperation;
      this.result.set(diagnosis);
      if (diagnosis.outcome !== 'PROPOSED') this.message.set(this.failures[diagnosis.outcome]);
    } catch {
      if (this.inputVersion === version) this.message.set('Diagnosis unavailable.');
    } finally {
      this.busy.set(false);
    }
  }
}
