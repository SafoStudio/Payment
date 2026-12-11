import { TestBed } from '@angular/core/testing';
import {
  DiagnoseSandboxOperationDocument,
  type DiagnoseSandboxOperationMutation,
} from '@core/graphql/graphql';
import { OrganizationApi } from '@core/graphql/organization-api';
import { UiLanguageService } from '@core/localization/ui-language.service';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { SandboxDiagnosticsComponent } from './sandbox-diagnostics.component';

describe('SANDBOX diagnosis', () => {
  const query = vi.fn();
  const mutate = vi.fn();
  const originalLanguage = document.documentElement.lang;
  const storageKey = 'psp-hub.language';
  const subjectId = 'cd93c795-5f9f-41f5-86a8-1a042f81026e';

  beforeEach(() => {
    localStorage.setItem(storageKey, 'en');
    query.mockReset().mockResolvedValue({ sandboxDiagnosticsAvailable: true });
    mutate.mockReset();
    TestBed.configureTestingModule({
      providers: [{ provide: OrganizationApi, useValue: { query, mutate } }],
    });
  });

  afterEach(() => {
    localStorage.removeItem(storageKey);
    document.documentElement.lang = originalLanguage;
    TestBed.resetTestingModule();
  });

  async function render() {
    const fixture = TestBed.createComponent(SandboxDiagnosticsComponent);
    fixture.detectChanges();
    await fixture.whenStable();
    return { fixture, root: fixture.nativeElement as HTMLElement };
  }

  function enterRecord(root: HTMLElement, value: string) {
    const input = root.querySelector('input')!;
    input.value = value;
    input.dispatchEvent(new Event('input'));
  }

  it('shows the localized model availability outcome and its audit ID', async () => {
    mutate.mockResolvedValue({
      diagnoseSandboxOperation: {
        outcome: 'MODEL_UNAVAILABLE',
        runId: 'diagnostic-run',
        proposal: null,
        evidenceCode: null,
      },
    });
    const { fixture, root } = await render();
    TestBed.inject(UiLanguageService).select('uk');
    enterRecord(root, subjectId);
    root.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true }));
    await fixture.whenStable();
    expect(mutate).toHaveBeenCalledWith(DiagnoseSandboxOperationDocument, {
      subject: 'PAYMENT',
      subjectId,
    });
    expect(root.querySelector('[role=status]')?.textContent).toBe('Локальна модель недоступна.');
    expect(root.textContent).toContain('diagnostic-run');
  });

  it('discards a recommendation when the operator changes the record during diagnosis', async () => {
    let complete!: (result: DiagnoseSandboxOperationMutation) => void;
    mutate.mockReturnValue(
      new Promise<DiagnoseSandboxOperationMutation>((resolve) => {
        complete = resolve;
      }),
    );
    const { fixture, root } = await render();
    enterRecord(root, subjectId);
    root.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true }));
    enterRecord(root, 'new record');
    complete({
      diagnoseSandboxOperation: {
        outcome: 'PROPOSED',
        proposal: 'CHECK_EXISTING_ATTEMPT',
        runId: 'old-diagnostic-run',
        evidenceCode: 'UNKNOWN',
      },
    });
    await fixture.whenStable();
    expect(root.textContent).not.toContain('old-diagnostic-run');
    expect(root.textContent).not.toContain('awaiting a provider outcome');
  });
});
