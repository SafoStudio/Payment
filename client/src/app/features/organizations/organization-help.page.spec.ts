import { signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { UiLanguageService } from '@core/localization/ui-language.service';
import { OrganizationContext } from '@core/organization/organization-context';
import { afterEach, describe, expect, it } from 'vitest';
import { OrganizationHelpPage } from './organization-help.page';

describe('Organization help', () => {
  const storageKey = 'psp-hub.language';
  const originalLanguage = document.documentElement.lang;

  afterEach(() => {
    localStorage.removeItem(storageKey);
    document.documentElement.lang = originalLanguage;
    TestBed.resetTestingModule();
  });

  it('shows translated instructions to readers and links only to permitted pages', async () => {
    localStorage.setItem(storageKey, 'en');
    const permissions = signal(new Set(['org:organization:read', 'org:payout:read']));
    TestBed.configureTestingModule({
      providers: [
        provideRouter([]),
        { provide: OrganizationContext, useValue: { can: (p: string) => permissions().has(p) } },
      ],
    });
    const fixture = TestBed.createComponent(OrganizationHelpPage);
    fixture.detectChanges();
    await fixture.whenStable();
    const root = fixture.nativeElement as HTMLElement;
    expect(root.querySelector('h2')?.textContent).toBe('Docs & FAQ');
    expect(root.querySelectorAll('summary')).toHaveLength(6);
    expect(Array.from(root.querySelectorAll('a'), (link) => link.textContent)).toEqual([
      'Open payouts',
    ]);
    expect(root.textContent).toContain('How do I connect my online store?');

    permissions.update((current) => new Set([...current, 'org:api_key:read', 'org:member:read']));
    await fixture.whenStable();
    expect(Array.from(root.querySelectorAll('a'), (link) => link.textContent)).toEqual([
      'Open API keys',
      'Open payouts',
      'Open members',
    ]);

    TestBed.inject(UiLanguageService).select('uk');
    await fixture.whenStable();
    expect(root.querySelector('summary')?.textContent).toBe('З чого почати?');
    expect(root.querySelectorAll('a')).toHaveLength(3);
  });
});
