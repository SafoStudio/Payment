import { Pipe, PipeTransform, inject } from '@angular/core';
import { formatDate } from '@shared/utils/date';
import { UiLanguageService } from './ui-language.service';

@Pipe({ name: 'uiDate', pure: false })
export class UiDatePipe implements PipeTransform {
  private readonly locale = inject(UiLanguageService);

  transform(value: string | null | undefined): string {
    return value ? formatDate(value, this.locale.language()) : '—';
  }
}
