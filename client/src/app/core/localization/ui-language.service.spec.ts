import { ChangeDetectionStrategy, Component, signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { afterEach, describe, expect, it } from 'vitest';
import { LanguageSwitcherComponent } from './language-switcher.component';
import { UiLanguageService } from './ui-language.service';
import { UiTextPipe } from './ui-text.pipe';

@Component({
  imports: [LanguageSwitcherComponent, UiTextPipe],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <app-language-switcher />
    <p>{{ message() | uiText }}</p>
  `,
})
class LanguageProbe {
  readonly message = signal('Organizations');
}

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
    fixture.detectChanges();
    await fixture.whenStable();
    const root = fixture.nativeElement as HTMLElement;
    const select = root.querySelector('select')!;
    const message = root.querySelector('p')!;
    expect(message.textContent).toBe('Organizations');

    select.value = 'uk';
    select.dispatchEvent(new Event('change'));
    await fixture.whenStable();
    expect(message.textContent).toBe('Організації');
    expect(document.documentElement.lang).toBe('uk');
    expect(localStorage.getItem(storageKey)).toBe('uk');

    fixture.componentInstance.message.set('Payment unavailable.');
    await fixture.whenStable();
    expect(message.textContent).toBe('Платіж недоступний.');

    fixture.destroy();
    TestBed.resetTestingModule();
    expect(TestBed.inject(UiLanguageService).language()).toBe('uk');
    const reloaded = TestBed.createComponent(LanguageProbe);
    reloaded.detectChanges();
    await reloaded.whenStable();
    const reloadedRoot = reloaded.nativeElement as HTMLElement;
    const reloadedSelect = reloadedRoot.querySelector('select')!;
    expect(reloadedSelect.value).toBe('uk');
    reloadedSelect.value = 'en';
    reloadedSelect.dispatchEvent(new Event('change'));
    await reloaded.whenStable();
    expect(reloadedRoot.querySelector('p')?.textContent).toBe('Organizations');
    expect(localStorage.getItem(storageKey)).toBe('en');
  });
});
