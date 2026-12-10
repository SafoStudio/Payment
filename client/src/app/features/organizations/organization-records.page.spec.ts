import { signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { ActivatedRoute } from '@angular/router';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { OrganizationApi } from '@core/graphql/organization-api';
import {
  OrganizationAccountsDocument,
  OrganizationBalancesDocument,
  OrganizationStatementDocument,
  type OrganizationAuditQuery,
  type OrganizationStatementQuery,
} from '@core/graphql/graphql';
import type { OrganizationScope } from '@core/graphql/request-lifetime';
import { OrganizationContext } from '@core/organization/organization-context';
import { OrganizationRecordsPage } from './organization-records.page';

type AuditPage = OrganizationAuditQuery['organizationAudit'];

class RecordsHarness extends OrganizationRecordsPage {
  more() {
    return this.load(true);
  }
  filter(currency: string) {
    this.currency = currency;
    return this.load(false);
  }
  state() {
    return {
      audit: this.audit(),
      balances: this.balances(),
      statement: this.statement(),
      hasMore: this.hasMore(),
      currency: this.currency,
      error: this.error(),
      busy: this.busy(),
    };
  }
}

function partition(organizationId: string): OrganizationScope {
  return { organizationId, environment: 'SANDBOX', signal: new AbortController().signal };
}

function page(id: string, nextCursor: string | null): AuditPage {
  return {
    items: [
      {
        id,
        subjectId: id,
        action: 'TEST',
        result: 'SUCCESS',
        actorKind: 'USER',
        actorId: 'identity',
        correlationId: id,
        source: null,
        serviceGrantId: null,
        automationRunId: null,
        initiatedBy: null,
        approvalId: null,
        reasonCode: null,
        causationId: null,
        createdAt: '2026-12-03T00:00:00Z',
      },
    ],
    hasMore: nextCursor !== null,
    nextCursor,
  };
}

describe('Organization records scope lifecycle', () => {
  const scope = signal<OrganizationScope | null>(null);
  const query = vi.fn();
  let kind: 'audit' | 'fees' | 'accounts';
  beforeEach(() => {
    TestBed.resetTestingModule();
    scope.set(partition('A'));
    query.mockReset();
    kind = 'audit';
    TestBed.configureTestingModule({
      providers: [
        { provide: OrganizationApi, useValue: { query } },
        {
          provide: OrganizationContext,
          useValue: {
            scope,
            view: signal({}),
            isCurrent: (candidate: OrganizationScope) => candidate === scope(),
            handleFailure: vi.fn().mockReturnValue(false),
          },
        },
        {
          provide: ActivatedRoute,
          useValue: {
            snapshot: {
              get data() {
                return { kind };
              },
            },
          },
        },
      ],
    });
  });

  it('clears audit rows and cursor on org switch and ignores a delayed old page', async () => {
    let complete!: (result: { organizationAudit: AuditPage }) => void;
    query
      .mockResolvedValueOnce({ organizationAudit: page('A-first', 'cursor-A') })
      .mockReturnValueOnce(new Promise((resolve) => (complete = resolve)))
      .mockResolvedValueOnce({ organizationAudit: page('B-first', null) });
    const records = TestBed.runInInjectionContext(() => new RecordsHarness());
    TestBed.tick();
    await vi.waitFor(() => expect(records.state().hasMore).toBe(true));
    const pending = records.more();
    expect(query.mock.calls[1][1]).toEqual({ after: 'cursor-A' });

    const b = partition('B');
    scope.set(b);
    TestBed.tick();
    expect(records.state().audit).toEqual([]);
    expect(records.state().hasMore).toBe(false);
    expect(query.mock.calls[2][1]).toEqual({ after: null });
    expect(query.mock.calls[2][2]).toBe(b);
    await vi.waitFor(() => expect(records.state().audit[0]?.id).toBe('B-first'));

    complete({ organizationAudit: page('A-late', 'cursor-A-next') });
    await pending;
    expect(records.state().audit.map((entry) => entry.id)).toEqual(['B-first']);
    expect(records.state().hasMore).toBe(false);
    expect(records.state().error).toBe('');
    expect(records.state().busy).toBe(false);
  });

  it('resets the fee currency filter before requesting another organization', async () => {
    kind = 'fees';
    query.mockResolvedValue({ organizationFeeAgreements: [] });
    const records = TestBed.runInInjectionContext(() => new RecordsHarness());
    TestBed.tick();
    await records.filter('EUR');
    const b = partition('B');
    scope.set(b);
    TestBed.tick();
    expect(records.state().currency).toBe('USD');
    expect(query).toHaveBeenLastCalledWith(expect.anything(), { currency: 'USD' }, b);
    await vi.waitFor(() => expect(records.state().busy).toBe(false));
  });

  it('never restores A balances or statement cursor after B has loaded', async () => {
    kind = 'accounts';
    let complete!: (value: OrganizationStatementQuery) => void;
    query.mockImplementation((document, _variables, candidate: OrganizationScope) => {
      if (document === OrganizationAccountsDocument)
        return Promise.resolve({ organizationAccounts: [] });
      if (document === OrganizationBalancesDocument)
        return Promise.resolve({
          organizationBalances: [
            {
              id: candidate.organizationId + '-account',
              currency: 'USD',
              kind: 'MERCHANT_AVAILABLE',
              amount: '999999999999999.99',
              postingCount: '1',
              lastPostedAt: null,
              asOf: '2026-12-03T00:00:00Z',
            },
          ],
        });
      if (document === OrganizationStatementDocument) {
        if (candidate.organizationId === 'A')
          return new Promise<OrganizationStatementQuery>((resolve) => (complete = resolve));
        return Promise.resolve({
          organizationStatement: { items: [], hasMore: false, nextCursor: null },
        });
      }
      return Promise.reject(new Error('Unexpected request'));
    });
    const records = TestBed.runInInjectionContext(() => new RecordsHarness());
    TestBed.tick();
    scope.set(partition('B'));
    TestBed.tick();
    await vi.waitFor(() => expect(records.state().balances[0]?.id).toBe('B-account'));
    complete({ organizationStatement: { items: [], hasMore: true, nextCursor: 'cursor-A' } });
    await vi.waitFor(() => expect(records.state().busy).toBe(false));
    expect(records.state().balances[0]?.id).toBe('B-account');
    expect(records.state().balances[0]?.amount).toBe('999999999999999.99');
    expect(records.state().statement).toEqual([]);
    expect(records.state().hasMore).toBe(false);
  });
});
