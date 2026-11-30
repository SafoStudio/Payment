import {
  ChangeDetectionStrategy,
  Component,
  input,
  output,
  signal,
  type OnInit,
} from '@angular/core';
import { toAppError } from '@core/graphql/error-handler';
import type { CreateFeeRuleInput, FeeType } from '@core/graphql/graphql';
import { feesApi, type FeeRule } from './fees.api';

interface RuleForm {
  name: string;
  transactionType: string;
  feeType: FeeType | '';
  fixedAmount: string;
  percentage: string;
  minAmount: string;
  maxAmount: string;
  currency: string;
  fromWalletId: string;
  toWalletId: string;
  isActive: boolean;
}

const moneyFields = [
  ['fixedAmount', 'Fixed amount'],
  ['percentage', 'Percentage'],
  ['minAmount', 'Min amount'],
  ['maxAmount', 'Max amount'],
] as const;

@Component({
  selector: 'app-fee-rule-form',
  templateUrl: './fee-rule-form.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class FeeRuleFormComponent implements OnInit {
  readonly rule = input<FeeRule>();
  readonly saved = output<void>();
  readonly cancelled = output<void>();

  protected readonly form = signal<RuleForm>({
    name: '',
    transactionType: '',
    feeType: '',
    fixedAmount: '',
    percentage: '',
    minAmount: '',
    maxAmount: '',
    currency: '',
    fromWalletId: '',
    toWalletId: '',
    isActive: true,
  });
  protected readonly formError = signal<string | null>(null);
  protected readonly formBusy = signal(false);
  protected readonly feeTypeOptions = [
    { value: 'FIXED', label: 'Fixed' },
    { value: 'PERCENTAGE', label: 'Percentage' },
    { value: 'MIXED', label: 'Mixed' },
    { value: 'TIERED', label: 'Tiered (not evaluated)' },
  ] as const;
  protected readonly transactionTypeOptions = [
    { value: 'TRANSFER', label: 'Transfer' },
    { value: 'TOP_UP', label: 'Top up' },
    { value: 'WITHDRAWAL', label: 'Withdrawal' },
    { value: 'REFUND', label: 'Refund' },
    { value: 'ADJUSTMENT', label: 'Adjustment' },
  ] as const;

  ngOnInit(): void {
    const rule = this.rule();
    if (!rule) return;
    this.form.set({
      name: rule.name,
      transactionType: rule.transactionType,
      feeType: rule.feeType,
      fixedAmount: rule.fixedAmount ?? '',
      percentage: rule.percentage ?? '',
      minAmount: rule.minAmount ?? '',
      maxAmount: rule.maxAmount ?? '',
      currency: rule.currency ?? '',
      fromWalletId: rule.fromWalletId ?? '',
      toWalletId: rule.toWalletId ?? '',
      isActive: rule.isActive,
    });
  }

  protected setField<Key extends keyof RuleForm>(key: Key, value: RuleForm[Key]): void {
    this.form.update((form) => ({ ...form, [key]: value }));
  }

  protected setFeeType(value: string): void {
    const option = this.feeTypeOptions.find((option) => option.value === value);
    this.setField('feeType', option?.value ?? '');
  }

  protected async save(): Promise<void> {
    if (this.formBusy()) return;
    this.formError.set(null);
    try {
      const input = buildInput(this.form());
      this.formBusy.set(true);
      await feesApi.save(input, this.rule()?.id);
      this.saved.emit();
    } catch (error) {
      this.formError.set(toAppError(error).message);
    } finally {
      this.formBusy.set(false);
    }
  }
}

function buildInput(form: RuleForm): CreateFeeRuleInput {
  const name = form.name.trim();
  if (!name) throw new Error('Name is required.');
  if (!form.transactionType) throw new Error('Transaction type is required.');
  if (!form.feeType) throw new Error('Fee type is required.');
  for (const [field, label] of moneyFields) {
    const value = form[field];
    if (value && !/^\d+(\.\d{1,2})?$/.test(value)) {
      throw new Error(`${label} must be a non-negative number with up to 2 decimals.`);
    }
  }
  if (form.currency && !/^[A-Z]{3}$/.test(form.currency)) {
    throw new Error('Currency must be a 3-letter code (e.g. USD).');
  }
  return {
    name,
    transactionType: form.transactionType,
    feeType: form.feeType,
    fixedAmount: form.fixedAmount || null,
    percentage: form.percentage || null,
    minAmount: form.minAmount || null,
    maxAmount: form.maxAmount || null,
    currency: form.currency || null,
    fromWalletId: form.fromWalletId.trim() || null,
    toWalletId: form.toWalletId.trim() || null,
    isActive: form.isActive,
  };
}
