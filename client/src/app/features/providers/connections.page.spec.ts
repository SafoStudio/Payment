import { signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { OrganizationApi } from '@core/graphql/organization-api';
import {
  PreviewRoutingDocument,
  RoutingRulesDocument,
  TenantProviderConnectionsDocument,
} from '@core/graphql/graphql';
import type { OrganizationScope } from '@core/graphql/request-lifetime';
import { OrganizationContext } from '@core/organization/organization-context';
import { ConnectionsPage } from './connections.page';

class ConnectionsHarness extends ConnectionsPage {
  edit() {
    this.providerId = 'provider-A';
    this.bindingId = 'binding-A';
    this.capabilityBinding = 'binding-A';
    this.method = 'WALLET';
    this.currency = 'EUR';
    this.amount = '999.00';
    this.priority = 55;
  }
  runPreview() {
    return this.preview();
  }
  state() {
    return {
      provider: this.providerId,
      binding: this.bindingId,
      capabilityBinding: this.capabilityBinding,
      method: this.method,
      currency: this.currency,
      amount: this.amount,
      priority: this.priority,
      decision: this.decision(),
      canWrite: this.can('org:routing:write'),
      busy: this.busy(),
    };
  }
}

describe('Connection form scope lifecycle', () => {
  const scope = signal<OrganizationScope | null>(null);
  const permissions = signal<string[]>([]);
  const query = vi.fn();
  beforeEach(() => {
    TestBed.resetTestingModule();
    scope.set({
      organizationId: 'A',
      environment: 'SANDBOX',
      signal: new AbortController().signal,
    });
    permissions.set(['org:provider_connection:read', 'org:routing:read', 'org:routing:write']);
    query.mockReset();
    TestBed.configureTestingModule({
      providers: [
        { provide: OrganizationApi, useValue: { query } },
        {
          provide: OrganizationContext,
          useValue: {
            scope,
            permissions,
            view: signal({ organization: { name: 'Organization' } }),
            isCurrent: (candidate: OrganizationScope) => candidate === scope(),
            handleFailure: vi.fn().mockReturnValue(false),
          },
        },
      ],
    });
  });

  it('clears edited forms and OWNER actions and rejects a late A preview after selecting VIEWER B', async () => {
    let complete!: (result: { previewRouting: { bindingId: string } }) => void;
    query.mockImplementation((document) => {
      if (document === PreviewRoutingDocument)
        return new Promise((resolve) => (complete = resolve));
      if (document === RoutingRulesDocument) return Promise.resolve({ routingRules: [] });
      if (document === TenantProviderConnectionsDocument)
        return Promise.resolve({
          providerCatalog: [],
          providerConnections: [],
          providerConnectionRequests: [],
        });
      return Promise.reject(new Error('Unexpected request'));
    });
    const connections = TestBed.runInInjectionContext(() => new ConnectionsHarness());
    TestBed.tick();
    await vi.waitFor(() => expect(connections.state().canWrite).toBe(true));
    connections.edit();
    const pending = connections.runPreview();
    permissions.set(['org:organization:read']);
    scope.set({
      organizationId: 'B',
      environment: 'SANDBOX',
      signal: new AbortController().signal,
    });
    TestBed.tick();
    expect(connections.state()).toEqual({
      provider: '',
      binding: '',
      capabilityBinding: '',
      method: 'CARD',
      currency: 'USD',
      amount: '10.00',
      priority: 10,
      decision: '',
      canWrite: false,
      busy: false,
    });
    await vi.waitFor(() => expect(connections.state().busy).toBe(false));
    complete({ previewRouting: { bindingId: 'binding-A' } });
    await pending;
    expect(connections.state().decision).toBe('');
    expect(connections.state().canWrite).toBe(false);
  });
});
