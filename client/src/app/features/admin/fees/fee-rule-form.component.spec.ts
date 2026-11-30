import { TestBed } from '@angular/core/testing';
import { describe, expect, it } from 'vitest';
import { FeeRuleFormComponent } from './fee-rule-form.component';
import type { FeeRule } from './fees.api';

describe('FeeRuleFormComponent', () => {
  it('selects the existing rule values when rendering the options for the first time', () => {
    const fixture = TestBed.createComponent(FeeRuleFormComponent);
    fixture.componentRef.setInput('rule', {
      id: 'fee-1',
      name: 'Refund fee',
      transactionType: 'REFUND',
      feeType: 'PERCENTAGE',
      percentage: '2.50',
      fixedAmount: null,
      minAmount: null,
      maxAmount: null,
      currency: 'EUR',
      fromWalletId: null,
      toWalletId: null,
      isActive: true,
      createdAt: '2026-11-01T00:00:00Z',
      updatedAt: '2026-11-01T00:00:00Z',
    } satisfies FeeRule);
    fixture.detectChanges();

    const form: HTMLElement = fixture.nativeElement;
    expect(Array.from(form.querySelectorAll('select'), (select) => select.value)).toEqual([
      'REFUND',
      'PERCENTAGE',
    ]);
  });
});
