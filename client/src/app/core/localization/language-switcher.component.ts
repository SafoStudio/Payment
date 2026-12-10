import { UiTextPipe } from '@core/localization/ui-text.pipe';
import { ChangeDetectionStrategy, Component, inject } from '@angular/core';
import { UiLanguageService } from './ui-language.service';

@Component({
  imports: [UiTextPipe],
  selector: 'app-language-switcher',
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <select
      class="language"
      [value]="locale.language()"
      [attr.aria-label]="locale.translate('Interface language') | uiText"
      (change)="select($event)"
    >
      <option value="en" lang="en">English</option>
      <option value="uk" lang="uk">Українська</option>
    </select>
  `,
  styles: `
    .language {
      min-height: 36px;
      border: 1px solid var(--color-border);
      border-radius: var(--radius-md);
      padding: 0 var(--space-sm);
      color: var(--color-text);
      background: var(--color-surface);
      font: inherit;
      cursor: pointer;
    }
  `,
})
export class LanguageSwitcherComponent {
  protected readonly locale = inject(UiLanguageService);

  protected select(event: Event): void {
    if (event.target instanceof HTMLSelectElement) this.locale.select(event.target.value);
  }
}
