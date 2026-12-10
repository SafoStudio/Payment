import { UiTextPipe } from '@core/localization/ui-text.pipe';
import { Component, inject } from '@angular/core';
import { RouterLink } from '@angular/router';
import { AuthService } from '@core/auth/auth.service';
import { LanguageSwitcherComponent } from '@core/localization/language-switcher.component';

@Component({
  selector: 'app-forbidden-page',
  imports: [UiTextPipe, RouterLink, LanguageSwitcherComponent],
  templateUrl: './forbidden.page.html',
  styleUrl: './forbidden.page.scss',
})
export class ForbiddenPage {
  protected readonly auth: AuthService = inject(AuthService);
}
