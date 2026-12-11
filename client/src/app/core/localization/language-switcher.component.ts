import { UiTextPipe } from '@core/localization/ui-text.pipe';
import { ChangeDetectionStrategy, Component, inject } from '@angular/core';
import { UiLanguageService } from './ui-language.service';

@Component({
  imports: [UiTextPipe],
  selector: 'app-language-switcher',
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <select
      class="ui-control language"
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
      --control-height: 36px;
      inline-size: auto;
      padding-inline-start: var(--space-sm);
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
