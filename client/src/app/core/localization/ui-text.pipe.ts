import { Pipe, PipeTransform, inject } from '@angular/core';
import { UiLanguageService } from './ui-language.service';

@Pipe({ name: 'uiText', pure: false })
export class UiTextPipe implements PipeTransform {
  private readonly locale = inject(UiLanguageService);

  transform<T>(value: T): T | string {
    return this.locale.translate(value);
  }
}
