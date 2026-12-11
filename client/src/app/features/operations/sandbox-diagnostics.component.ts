import { ChangeDetectionStrategy, Component, inject, signal, type OnInit } from '@angular/core';
import { FormsModule } from '@angular/forms';
import {
  DiagnoseSandboxOperationDocument,
  SandboxDiagnosticsAvailableDocument,
  type DiagnoseSandboxOperationMutation,
  type SandboxDiagnosticSubject,
} from '@core/graphql/graphql';
import { OrganizationApi } from '@core/graphql/organization-api';
import { UiTextPipe } from '@core/localization/ui-text.pipe';

type Diagnosis = DiagnoseSandboxOperationMutation['diagnoseSandboxOperation'];

@Component({
  selector: 'app-sandbox-diagnostics',
  imports: [FormsModule, UiTextPipe],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    @if (available()) {
      <h2>{{ 'AI diagnosis' | uiText }}</h2>
      <p>{{ 'Review a suggested investigation step for a SANDBOX record.' | uiText }}</p>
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
      @if (message()) {
        <p role="status">{{ message() | uiText }}</p>
      }
      @if (result(); as diagnosis) {
        @if (diagnosis.evidenceCode) {
          <p>{{ 'Recorded evidence' | uiText }} · {{ diagnosis.evidenceCode | uiText }}</p>
        }
        @if (diagnosis.proposal; as proposal) {
          <p>{{ proposals[proposal] | uiText }}</p>
        }
        @if (diagnosis.runId) {
          <p>{{ 'Diagnostic run ID' | uiText }} · {{ diagnosis.runId }}</p>
        }
      }
    }
  `,
})
export class SandboxDiagnosticsComponent implements OnInit {
  private readonly api = inject(OrganizationApi);
  protected readonly available = signal(false);
  protected readonly busy = signal(false);
  protected readonly result = signal<Diagnosis | null>(null);
  protected readonly message = signal('');
  private inputVersion = 0;
  protected subject: SandboxDiagnosticSubject = 'PAYMENT';
  protected subjectId = '';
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
    const subjectId = this.subjectId.trim();
    if (!this.available() || this.busy() || !subjectId) return;
    this.clear();
    const version = this.inputVersion;
    this.busy.set(true);
    try {
      const response = await this.api.mutate(DiagnoseSandboxOperationDocument, {
        subject: this.subject,
        subjectId,
      });
      if (this.inputVersion !== version) return;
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
