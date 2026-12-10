import { DOCUMENT, Injectable, inject, signal } from '@angular/core';
import { UKRAINIAN_TEXT } from './ukrainian-text';

export type UiLanguage = 'en' | 'uk';

const STORAGE_KEY = 'psp-hub.language';

@Injectable({ providedIn: 'root' })
export class UiLanguageService {
  private readonly document = inject(DOCUMENT);
  private readonly selected = signal<UiLanguage>(this.initialLanguage());
  readonly language = this.selected.asReadonly();

  constructor() {
    this.document.documentElement.lang = this.language();
  }

  select(value: string): void {
    if (value !== 'en' && value !== 'uk') return;
    this.selected.set(value);
    this.document.documentElement.lang = value;
    try {
      this.document.defaultView?.localStorage.setItem(STORAGE_KEY, value);
    } catch {
      // The current selection still works when browser storage is unavailable.
    }
  }

  translate<T>(value: T): T | string {
    return this.language() === 'uk' &&
      typeof value === 'string' &&
      Object.hasOwn(UKRAINIAN_TEXT, value)
      ? UKRAINIAN_TEXT[value]
      : value;
  }

  private initialLanguage(): UiLanguage {
    const window = this.document.defaultView;
    try {
      const saved = window?.localStorage.getItem(STORAGE_KEY);
      if (saved === 'en' || saved === 'uk') return saved;
    } catch {
      // Use the browser preference when storage is unavailable.
    }
    return /^uk(?:-|$)/i.test(window?.navigator.language ?? '') ? 'uk' : 'en';
  }
}
