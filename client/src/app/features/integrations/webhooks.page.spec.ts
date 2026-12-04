import { signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { OrganizationApi } from '@core/graphql/organization-api';
import { OrganizationContext } from '@core/organization/organization-context';
import {
  MerchantWebhookEndpointsDocument,
  MerchantWebhookDeliveriesDocument,
  MerchantWebhookAttemptsDocument,
} from '@core/graphql/graphql';
import type { OrganizationScope } from '@core/graphql/request-lifetime';
import { WebhooksPage } from './webhooks.page';

class WebhooksHarness extends WebhooksPage {
  add() {
    this.url = 'https://merchant.example/events';
    return this.create();
  }
  inspectDelivery() {
    return this.inspect('delivery-A');
  }
  replayDelivery() {
    return this.replay('delivery-A');
  }
  state() {
    return {
      secret: this.secret(),
      endpoint: this.secretEndpoint(),
      attempts: this.attempts(),
      inspected: this.inspected(),
      busy: this.busy(),
      message: this.message(),
      cursor: this.nextCursor(),
    };
  }
}

describe('Merchant webhook workspace isolation', () => {
  const scope = signal<OrganizationScope | null>(null);
  const query = vi.fn();
  const mutate = vi.fn();
  const select = (organizationId: string) =>
    scope.set({ organizationId, environment: 'SANDBOX', signal: new AbortController().signal });
  beforeEach(() => {
    TestBed.resetTestingModule();
    select('A');
    query.mockReset();
    mutate.mockReset();
    query.mockImplementation((document) => {
      if (document === MerchantWebhookEndpointsDocument)
        return Promise.resolve({ merchantWebhookEndpoints: [] });
      if (document === MerchantWebhookDeliveriesDocument)
        return Promise.resolve({
          merchantWebhookDeliveries: { items: [], hasMore: false, nextCursor: null },
        });
      if (document === MerchantWebhookAttemptsDocument)
        return Promise.resolve({ merchantWebhookAttempts: [] });
      return Promise.reject(new Error('Unexpected operation'));
    });
    TestBed.configureTestingModule({
      providers: [
        { provide: OrganizationApi, useValue: { query, mutate } },
        {
          provide: OrganizationContext,
          useValue: {
            scope,
            view: signal({ organization: { id: 'A' } }),
            isCurrent: (value: OrganizationScope) => value === scope(),
            handleFailure: vi.fn().mockReturnValue(false),
          },
        },
      ],
    });
  });
  async function page() {
    const result = TestBed.runInInjectionContext(() => new WebhooksHarness());
    TestBed.tick();
    await vi.waitFor(() => expect(result.state().busy).toBe(false));
    return result;
  }
  it('clears the signing secret and history when the organization or identity scope disappears', async () => {
    const hooks = await page();
    mutate.mockResolvedValue({
      createMerchantWebhook: { secret: 'secret-A', endpoint: { id: 'endpoint-A' } },
    });
    await hooks.add();
    expect(hooks.state().secret).toBe('secret-A');
    scope.set(null);
    TestBed.tick();
    expect(hooks.state()).toEqual({
      secret: '',
      endpoint: '',
      attempts: [],
      inspected: '',
      busy: false,
      message: '',
      cursor: null,
    });
  });
  it('ignores a late secret response from a previous organization', async () => {
    const hooks = await page();
    let complete!: (value: unknown) => void;
    mutate.mockImplementation(
      () =>
        new Promise((resolve) => {
          complete = resolve;
        }),
    );
    const pending = hooks.add();
    select('B');
    TestBed.tick();
    await vi.waitFor(() => expect(hooks.state().busy).toBe(false));
    complete({ createMerchantWebhook: { secret: 'secret-A', endpoint: { id: 'endpoint-A' } } });
    await pending;
    expect(hooks.state().secret).toBe('');
    expect(hooks.state().endpoint).toBe('');
  });
  it('ignores old attempt details after switching organizations', async () => {
    const hooks = await page();
    let complete!: (value: unknown) => void;
    query.mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          complete = resolve;
        }),
    );
    const pending = hooks.inspectDelivery();
    select('B');
    TestBed.tick();
    await vi.waitFor(() => expect(hooks.state().busy).toBe(false));
    complete({ merchantWebhookAttempts: [{ id: 'private-attempt-A' }] });
    await pending;
    expect(hooks.state().attempts).toEqual([]);
    expect(hooks.state().inspected).toBe('');
  });
  it('reports when a delivery cannot be replayed instead of claiming it was queued', async () => {
    const hooks = await page();
    mutate.mockResolvedValue({ replayMerchantWebhook: false });
    await hooks.replayDelivery();
    expect(hooks.state().message).toContain('Replay unavailable');
  });
});
