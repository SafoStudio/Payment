import { UiTextPipe } from '@core/localization/ui-text.pipe';
import { ChangeDetectionStrategy, Component, computed, signal, type OnInit } from '@angular/core';
import { toAppError, type AppError } from '@core/graphql/error-handler';
import { MeProfileDocument, UpdateMeDocument, type MeProfileQuery } from '@core/graphql/graphql';
import { mutate, queryFromNetwork } from '@core/graphql/request';
import { UiDatePipe } from '@core/localization/ui-date.pipe';
import { PasskeysPanelComponent } from './passkeys-panel.component';

type Profile = NonNullable<MeProfileQuery['me']>;
type Draft = { phone: string; firstName: string; lastName: string };

@Component({
  selector: 'app-settings-page',
  imports: [UiDatePipe, UiTextPipe, PasskeysPanelComponent],
  templateUrl: './settings-page.component.html',
  styleUrl: './settings-page.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class SettingsPageComponent implements OnInit {
  private readonly draft = signal<Draft>({ phone: '', firstName: '', lastName: '' });

  protected readonly profile = signal<Profile | null>(null);
  protected readonly loading = signal(true);
  protected readonly error = signal<AppError | null>(null);
  protected readonly saving = signal(false);
  protected readonly saveError = signal<string | null>(null);
  protected readonly savedAt = signal<string | null>(null);
  protected readonly phone = computed(() => this.draft().phone);
  protected readonly firstName = computed(() => this.draft().firstName);
  protected readonly lastName = computed(() => this.draft().lastName);
  protected readonly canSave = computed(() => {
    const profile = this.profile();
    return (
      !!profile &&
      !this.saving() &&
      (this.phone() !== (profile.phone ?? '') ||
        this.firstName() !== profile.firstName ||
        this.lastName() !== profile.lastName)
    );
  });

  ngOnInit(): void {
    void this.load();
  }

  protected async load(): Promise<void> {
    this.loading.set(true);
    this.error.set(null);
    try {
      const { me } = await queryFromNetwork(MeProfileDocument, {});
      if (!me) throw new Error('The account profile is unavailable.');
      this.applyProfile(me);
    } catch (error) {
      this.error.set(toAppError(error));
    } finally {
      this.loading.set(false);
    }
  }

  protected setDraft(field: keyof Draft, value: string): void {
    this.draft.update((draft) => ({ ...draft, [field]: value }));
    this.savedAt.set(null);
  }

  protected reset(): void {
    const profile = this.profile();
    if (profile) this.applyProfile(profile);
    this.saveError.set(null);
    this.savedAt.set(null);
  }

  protected async save(): Promise<void> {
    const profile = this.profile();
    if (!profile || !this.canSave()) return;
    const phone = this.phone().trim();
    const firstName = this.firstName().trim();
    const lastName = this.lastName().trim();

    if (!firstName || !lastName) {
      this.saveError.set(!firstName ? 'First name is required.' : 'Last name is required.');
      return;
    }

    this.saving.set(true);
    this.saveError.set(null);
    try {
      const { updateMe } = await mutate(UpdateMeDocument, {
        input: { phone: phone || null, firstName, lastName },
      });
      this.applyProfile({ ...profile, ...updateMe });
      this.savedAt.set(updateMe.updatedAt);
    } catch (error) {
      this.saveError.set(toAppError(error).message);
    } finally {
      this.saving.set(false);
    }
  }

  private applyProfile(profile: Profile): void {
    this.profile.set(profile);
    this.draft.set({
      phone: profile.phone ?? '',
      firstName: profile.firstName,
      lastName: profile.lastName,
    });
  }
}
