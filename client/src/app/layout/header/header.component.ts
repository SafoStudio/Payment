import { ChangeDetectionStrategy, Component, inject } from '@angular/core';
import { NavMenuComponent } from '../nav-menu/nav-menu.component';
import { UserMenuComponent } from '../user-menu/user-menu.component';
import { ThemeService } from '@core/theme/theme.service';
import { OrganizationSelectorComponent } from '@core/organization/organization-selector.component';
import { LanguageSwitcherComponent } from '@core/localization/language-switcher.component';
import { UiTextPipe } from '@core/localization/ui-text.pipe';

@Component({
  selector: 'app-header',
  standalone: true,
  imports: [
    NavMenuComponent,
    UserMenuComponent,
    OrganizationSelectorComponent,
    LanguageSwitcherComponent,
    UiTextPipe,
  ],
  templateUrl: './header.component.html',
  styleUrl: './header.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class HeaderComponent {
  private readonly theme = inject(ThemeService);

  readonly isDark = this.theme.isDark;

  toggleTheme(): void {
    this.theme.toggle();
  }
}
