import { UiTextPipe } from '@core/localization/ui-text.pipe';
import {
  ChangeDetectionStrategy,
  Component,
  computed,
  input,
  linkedSignal,
  output,
} from '@angular/core';
import type { UpdateUserInput, UserQuery } from '@core/graphql/graphql';

type Draft = Required<Pick<UpdateUserInput, 'email' | 'phone' | 'firstName' | 'lastName'>>;

@Component({
  imports: [UiTextPipe],
  selector: 'app-user-profile-form',
  templateUrl: './user-profile-form.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class UserProfileFormComponent {
  readonly user = input.required<UserQuery['user']>();
  readonly busy = input(false);
  readonly saved = output<UpdateUserInput>();

  private readonly initial = computed<Draft>(() => {
    const { email, phone, firstName, lastName } = this.user();
    return { email, phone: phone ?? '', firstName, lastName };
  });
  protected readonly draft = linkedSignal(() => this.initial());
  private readonly changes = computed(() => {
    const initial = this.initial();
    const draft = this.draft();
    const changes: UpdateUserInput = {};
    for (const field of ['email', 'phone', 'firstName', 'lastName'] as const) {
      if (draft[field] !== initial[field]) changes[field] = draft[field];
    }
    return changes;
  });
  protected readonly canSave = computed(() => Object.keys(this.changes()).length > 0);

  protected setField(field: keyof Draft, value: string): void {
    this.draft.update((draft) => ({ ...draft, [field]: value }));
  }

  protected save(): void {
    if (!this.busy() && this.canSave()) this.saved.emit(this.changes());
  }
}
