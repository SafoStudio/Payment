import {
  ChangeDetectionStrategy,
  Component,
  computed,
  inject,
  signal,
  type OnInit,
} from '@angular/core';
import { AuthService } from '@core/auth/auth.service';
import { toAppError, type AppError } from '@core/graphql/error-handler';
import { formatDate } from '@shared/utils/date';
import { FeeRuleFormComponent } from './fee-rule-form.component';
import { feesApi, type FeeRule } from './fees.api';

@Component({
  selector: 'app-fees-page',
  imports: [FeeRuleFormComponent],
  templateUrl: './fees-page.component.html',
  styleUrl: './fees-page.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class FeesPageComponent implements OnInit {
  private readonly auth = inject(AuthService);

  protected readonly rules = signal<readonly FeeRule[]>([]);
  protected readonly loading = signal(true);
  protected readonly error = signal<AppError | null>(null);
  protected readonly editor = signal<{ rule?: FeeRule } | null>(null);
  protected readonly deleteBusyId = signal<string | null>(null);
  protected readonly deleteError = signal<string | null>(null);
  protected readonly canManage = computed(() => this.auth.hasPermission('fee_rule:manage'));
  protected readonly formatDate = formatDate;

  ngOnInit(): void {
    void this.load();
  }

  protected async load(): Promise<void> {
    this.loading.set(true);
    this.error.set(null);
    try {
      this.rules.set(await feesApi.list());
    } catch (error) {
      this.error.set(toAppError(error));
    } finally {
      this.loading.set(false);
    }
  }

  protected openCreate(): void {
    this.editor.set({});
  }

  protected openEdit(rule: FeeRule): void {
    this.editor.set({ rule });
  }

  protected ruleSaved(): void {
    this.editor.set(null);
    void this.load();
  }

  protected async deleteRule(rule: FeeRule): Promise<void> {
    if (!this.canManage() || this.deleteBusyId() || this.editor()) return;
    if (!confirm(`Delete fee rule "${rule.name}"? This cannot be undone.`)) return;

    this.deleteBusyId.set(rule.id);
    this.deleteError.set(null);
    try {
      await feesApi.remove(rule.id);
      await this.load();
    } catch (error) {
      this.deleteError.set(toAppError(error).message);
    } finally {
      this.deleteBusyId.set(null);
    }
  }
}
