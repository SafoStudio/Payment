import { ChangeDetectionStrategy, Component } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { afterEach, describe, expect, it } from 'vitest';
import { UiLanguageService } from './ui-language.service';
import { UiTextPipe } from './ui-text.pipe';

@Component({
  imports: [UiTextPipe],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `{{ 'Organizations' | uiText }}`,
})
class LanguageProbe {}

describe('Interface language', () => {
  const storageKey = 'psp-hub.language';
  const originalLanguage = document.documentElement.lang;

  afterEach(() => {
    localStorage.removeItem(storageKey);
    document.documentElement.lang = originalLanguage;
    TestBed.resetTestingModule();
  });

  it('refreshes an OnPush view, updates the document and persists the selection', async () => {
    localStorage.setItem(storageKey, 'en');
    const fixture = TestBed.createComponent(LanguageProbe);
    const locale = TestBed.inject(UiLanguageService);
    fixture.detectChanges();
    await fixture.whenStable();
    expect(fixture.nativeElement.textContent).toContain('Organizations');

    locale.select('uk');
    await fixture.whenStable();
    expect(fixture.nativeElement.textContent).toContain('Організації');
    expect(document.documentElement.lang).toBe('uk');
    expect(localStorage.getItem(storageKey)).toBe('uk');

    fixture.destroy();
    TestBed.resetTestingModule();
    expect(TestBed.inject(UiLanguageService).language()).toBe('uk');
  });
});
