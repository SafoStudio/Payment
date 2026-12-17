import { TestBed } from '@angular/core/testing';
import { signal } from '@angular/core';
import { ActivatedRoute } from '@angular/router';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { AuthService } from '@core/auth/auth.service';
import { OrganizationApi } from '@core/graphql/organization-api';
import { OrganizationContext } from '@core/organization/organization-context';
import { TreasuryPage } from './treasury.page';

class Harness extends TreasuryPage {
  reload() {
    return this.load(false);
  }
  values() {
    return this.rows();
  }
  request() {
    return this.act('request');
  }
  recovery() {
    return this.act('recovery');
  }
  intent() {
    return this.key;
  }
}
describe('Treasury request lifetime', () => {
  const query = vi.fn();
  const mutate = vi.fn();
  const scope = signal<{
    organizationId: string;
    environment: 'SANDBOX';
    signal: AbortSignal;
  } | null>(null);
  beforeEach(() => {
    TestBed.resetTestingModule();
    sessionStorage.clear();
    query.mockReset();
    mutate.mockReset();
    scope.set(null);
    TestBed.configureTestingModule({
      providers: [
        { provide: AuthService, useValue: { user: signal({ id: 'alice' }) } },
        { provide: OrganizationContext, useValue: { scope, can: () => true } },
        { provide: OrganizationApi, useValue: { query, mutate } },
        { provide: ActivatedRoute, useValue: { snapshot: { data: {} } } },
      ],
    });
  });
  it('does not query outside a resolved organization', async () => {
    const page = TestBed.runInInjectionContext(() => new Harness());
    await page.reload();
    expect(query).not.toHaveBeenCalled();
  });
  it('preserves the payout idempotency key after a failed request', async () => {
    scope.set({
      organizationId: 'A',
      environment: 'SANDBOX',
      signal: new AbortController().signal,
    });
    mutate.mockRejectedValue(new Error('Timeout'));
    const page = TestBed.runInInjectionContext(() => new Harness());
    const key = page.intent();
    await page.request();
    expect(page.intent()).toBe(key);
  });
  it('restores an uncertain payout reference only for its original scope', async () => {
    const tenant = { environment: 'SANDBOX' as const, signal: new AbortController().signal };
    scope.set({ ...tenant, organizationId: 'A' });
    query.mockResolvedValue({ treasuryEntries: { items: [], hasMore: false, nextCursor: null } });
    mutate.mockRejectedValue(new Error('Timeout'));
    const original = TestBed.runInInjectionContext(() => new Harness());
    TestBed.tick();
    await original.reload();
    await original.request();
    const retry = TestBed.runInInjectionContext(() => new Harness());
    TestBed.tick();
    expect(retry.intent()).toBe(original.intent());
    const pending = retry.intent();
    scope.set({ ...tenant, organizationId: 'B' });
    TestBed.tick();
    expect(retry.intent()).not.toBe(pending);
  });
  it('keeps the original payout reference across a successful recovery and retry', async () => {
    scope.set({
      organizationId: 'A',
      environment: 'SANDBOX',
      signal: new AbortController().signal,
    });
    query.mockResolvedValue({ treasuryEntries: { items: [], hasMore: false, nextCursor: null } });
    mutate.mockRejectedValueOnce(new Error('Timeout')).mockResolvedValue({});
    const page = TestBed.runInInjectionContext(() => new Harness());
    await page.request();
    await page.recovery();
    await page.request();
    const [first, recovery, retry] = mutate.mock.calls;
    expect(recovery[1].requestReference).not.toBe(first[1].input.requestReference);
    expect(retry[1].input.requestReference).toBe(first[1].input.requestReference);
    expect(page.intent()).not.toBe(first[1].input.requestReference);
  });
  it('ignores an older list response after a newer refresh', async () => {
    scope.set({
      organizationId: 'A',
      environment: 'SANDBOX',
      signal: new AbortController().signal,
    });
    let finish!: (value: unknown) => void;
    query.mockReturnValueOnce(new Promise((resolve) => (finish = resolve)));
    query.mockResolvedValueOnce({
      treasuryEntries: { items: [], hasMore: false, nextCursor: null },
    });
    const page = TestBed.runInInjectionContext(() => new Harness());
    const old = page.reload();
    await page.reload();
    finish({ treasuryEntries: { items: [{ id: 'old' }], hasMore: false, nextCursor: null } });
    await old;
    expect(page.values()).toEqual([]);
  });
});
