import { signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { OrganizationApi } from '@core/graphql/organization-api';
import { OrganizationContext } from '@core/organization/organization-context';
import type { OrganizationScope } from '@core/graphql/request-lifetime';
import { ApiKeysPage } from './api-keys.page';

class KeysHarness extends ApiKeysPage {
  createKey() {
    this.label = 'Server';
    return this.issue();
  }
  revokeKey() {
    return this.revoke('key-A');
  }
  state() {
    return { secret: this.secret(), busy: this.busy(), error: this.error(), keys: this.keys() };
  }
}

describe('API key secret lifetime', () => {
  const scope = signal<OrganizationScope | null>(null);
  const query = vi.fn();
  const mutate = vi.fn();
  function select(organizationId: string) {
    scope.set({ organizationId, environment: 'SANDBOX', signal: new AbortController().signal });
  }
  beforeEach(() => {
    TestBed.resetTestingModule();
    select('A');
    query
      .mockReset()
      .mockResolvedValue({ organizationApiKeys: { items: [], hasMore: false, nextCursor: null } });
    mutate.mockReset();
    TestBed.configureTestingModule({
      providers: [
        { provide: OrganizationApi, useValue: { query, mutate } },
        {
          provide: OrganizationContext,
          useValue: {
            scope,
            view: signal({ organization: { id: 'A' } }),
            isCurrent: (candidate: OrganizationScope) => candidate === scope(),
            handleFailure: vi.fn().mockReturnValue(false),
          },
        },
      ],
    });
  });

  async function page() {
    const result = TestBed.runInInjectionContext(() => new KeysHarness());
    TestBed.tick();
    await vi.waitFor(() => expect(result.state().busy).toBe(false));
    return result;
  }

  it('shows a newly issued secret then erases it when the organization changes', async () => {
    const keys = await page();
    mutate.mockResolvedValue({ issueOrganizationApiKey: { secret: 'secret-A' } });
    await keys.createKey();
    expect(keys.state().secret).toBe('secret-A');
    select('B');
    TestBed.tick();
    expect(keys.state().secret).toBe('');
    await vi.waitFor(() => expect(keys.state().busy).toBe(false));
    expect(query).toHaveBeenCalledTimes(3);
  });

  it('ignores a late issue response from the previous organization', async () => {
    const keys = await page();
    let complete!: (value: unknown) => void;
    mutate.mockImplementation(
      () =>
        new Promise((resolve) => {
          complete = resolve;
        }),
    );
    const pending = keys.createKey();
    select('B');
    TestBed.tick();
    await vi.waitFor(() => expect(keys.state().busy).toBe(false));
    complete({ issueOrganizationApiKey: { secret: 'secret-A' } });
    await pending;
    expect(keys.state().secret).toBe('');
    expect(query).toHaveBeenCalledTimes(2);
  });

  it('does not erase a new organization secret when an old revoke finishes', async () => {
    const keys = await page();
    let complete!: (value: unknown) => void;
    mutate.mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          complete = resolve;
        }),
    );
    const pending = keys.revokeKey();
    select('B');
    TestBed.tick();
    await vi.waitFor(() => expect(keys.state().busy).toBe(false));
    mutate.mockResolvedValue({ issueOrganizationApiKey: { secret: 'secret-B' } });
    await keys.createKey();
    complete({ revokeOrganizationApiKey: true });
    await pending;
    expect(keys.state().secret).toBe('secret-B');
  });
});
