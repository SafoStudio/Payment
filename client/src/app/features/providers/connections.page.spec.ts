import { signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { OrganizationApi } from '@core/graphql/organization-api';
import {
  PaymentRoutingDocument,
  PreviewRoutingDocument,
  RoutingMetricsDocument,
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
      decision: null,
      canWrite: false,
      busy: false,
    });
    await vi.waitFor(() => expect(connections.state().busy).toBe(false));
    complete({ previewRouting: { bindingId: 'binding-A' } });
    await pending;
    expect(connections.state().decision).toBeNull();
    expect(connections.state().canWrite).toBe(false);
  });

  it('shows the saved failover reason and the measured approval and error denominators', async () => {
    permissions.set([...permissions(), 'org:payment:read']);
    const primary = {
      bindingId: 'primary-connection',
      adapter: 'atlas-card-mock',
      ruleId: 'primary-rule',
      ruleVersion: '2',
      priority: 10,
    };
    query.mockImplementation((document) => {
      if (document === RoutingRulesDocument) return Promise.resolve({ routingRules: [] });
      if (document === TenantProviderConnectionsDocument)
        return Promise.resolve({
          providerCatalog: [],
          providerConnections: [],
          providerConnectionRequests: [],
        });
      if (document === PaymentRoutingDocument)
        return Promise.resolve({
          paymentRouting: {
            paymentId: '31699f4d-ef28-43e3-a1be-8cbe9439db02',
            snapshotVersion: 2,
            reason: 'PRIMARY_NOT_EXECUTED',
            activeBindingId: 'fallback-connection',
            primary,
            fallback: {
              ...primary,
              bindingId: 'fallback-connection',
              adapter: 'summit-pay-mock',
              ruleId: 'fallback-rule',
              priority: 20,
            },
          },
        });
      if (document === RoutingMetricsDocument)
        return Promise.resolve({
          routingMetrics: [
            {
              accountId: 'atlas-account',
              adapter: 'atlas-card-mock',
              operationKind: 'SALE',
              approvals: 3,
              declines: 1,
              submissions: 5,
              technicalErrors: 1,
              p50Millis: 15,
              p95Millis: 40,
            },
            {
              accountId: 'summit-account',
              adapter: 'summit-pay-mock',
              operationKind: 'REFUND',
              approvals: 1,
              declines: 0,
              submissions: 0,
              technicalErrors: 0,
              p50Millis: null,
              p95Millis: null,
            },
          ],
        });
      return Promise.reject(new Error('Unexpected request'));
    });
    const fixture = TestBed.createComponent(ConnectionsPage);
    const view: HTMLElement = fixture.nativeElement;
    fixture.detectChanges();
    const input = await vi.waitFor(() => {
      fixture.detectChanges();
      const field = view.querySelector<HTMLInputElement>('input[name="paymentId"]');
      expect(field).not.toBeNull();
      return field!;
    });
    const form = input.form!;
    input.value = '31699f4d-ef28-43e3-a1be-8cbe9439db02';
    input.dispatchEvent(new Event('input'));
    form.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    await fixture.whenStable();
    fixture.detectChanges();
    expect(query).toHaveBeenCalledWith(PaymentRoutingDocument, { paymentId: input.value }, scope());
    expect(view.querySelector('dl')?.textContent).toContain('could never execute');
    expect(view.querySelector('dl')?.textContent).toContain('fallback-rule');

    const metricsButton = [...view.querySelectorAll('button')].find(
      (button) => button.textContent?.trim() === 'Load provider metrics',
    )!;
    metricsButton.click();
    await fixture.whenStable();
    fixture.detectChanges();
    expect(query).toHaveBeenCalledWith(RoutingMetricsDocument, {}, scope());
    const rows = view.querySelectorAll('tbody tr');
    expect(rows[0].textContent).toContain('75.0% (3/4)');
    expect(rows[0].textContent).toContain('20.0% (1/5)');
    expect(rows[0].textContent).toContain('15 / 40');
    expect(rows[1].textContent).toContain('— / —');
  });
});
