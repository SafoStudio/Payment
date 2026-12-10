import { TestBed } from '@angular/core/testing';
import { AuthService } from '@core/auth/auth.service';
import { SetOrganizationSalesHoldDocument } from '@core/graphql/graphql';
import { OrganizationApi } from '@core/graphql/organization-api';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { PlatformOperationsPage } from './platform-operations.page';

class OperationsHarness extends PlatformOperationsPage {
  check(organizationId: string) {
    this.organizationId = organizationId;
    return this.loadHold();
  }

  change() {
    return this.changeHold();
  }

  status() {
    return this.hold();
  }
}

describe('Organization sales hold controls', () => {
  const query = vi.fn();
  const mutate = vi.fn();
  let page: OperationsHarness;

  beforeEach(() => {
    query.mockReset();
    mutate.mockReset();
    TestBed.configureTestingModule({
      providers: [
        { provide: AuthService, useValue: {} },
        { provide: OrganizationApi, useValue: { query, mutate } },
      ],
    });
    page = TestBed.runInInjectionContext(() => new OperationsHarness());
  });

  afterEach(() => {
    vi.restoreAllMocks();
    TestBed.resetTestingModule();
  });

  it('clears the displayed state when a status refresh fails', async () => {
    query
      .mockResolvedValueOnce({ organizationSalesHold: true })
      .mockRejectedValueOnce(new Error('Status unavailable'));

    await page.check('organization');
    expect(page.status()).toBe(true);
    await page.check('organization');
    expect(page.status()).toBeNull();
    await page.change();
    expect(mutate).not.toHaveBeenCalled();
  });

  it('requires a fresh read after losing the response to a hold change', async () => {
    vi.spyOn(window, 'confirm').mockReturnValue(true);
    query
      .mockResolvedValueOnce({ organizationSalesHold: false })
      .mockResolvedValueOnce({ organizationSalesHold: true });
    mutate
      .mockRejectedValueOnce(new Error('Response lost'))
      .mockResolvedValueOnce({ setOrganizationSalesHold: false });

    await page.check('organization');
    await page.change();
    expect(mutate).toHaveBeenCalledWith(SetOrganizationSalesHoldDocument, {
      organizationId: 'organization',
      held: true,
    });
    expect(page.status()).toBeNull();
    await page.change();
    expect(mutate).toHaveBeenCalledTimes(1);

    await page.check('organization');
    await page.change();
    expect(mutate).toHaveBeenLastCalledWith(SetOrganizationSalesHoldDocument, {
      organizationId: 'organization',
      held: false,
    });
    expect(page.status()).toBe(false);
  });
});
