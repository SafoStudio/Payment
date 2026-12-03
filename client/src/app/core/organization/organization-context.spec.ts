import { signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { Router } from '@angular/router';
import { Subject } from 'rxjs';
import { CombinedError } from '@urql/core';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { AuthService } from '@core/auth/auth.service';
import { OrganizationApi } from '@core/graphql/organization-api';
import { MyOrganizationsDocument, type OrganizationContextFragment } from '@core/graphql/graphql';
import { OrganizationContext } from './organization-context';
import { identityRequests } from '@core/graphql/request-lifetime';

function view(id: string, role: 'OWNER' | 'VIEWER'): OrganizationContextFragment {
  return {
    organization: { id, name: id, status: 'ACTIVE', version: '0' },
    membership: {
      id: 'member-' + id,
      organizationId: id,
      userId: 'identity',
      role,
      status: 'ACTIVE',
      version: '0',
    },
    permissions:
      role === 'OWNER' ? ['org:member:manage', 'org:organization:read'] : ['org:organization:read'],
  };
}
function deferred() {
  let resolve!: (value: { currentOrganization: OrganizationContextFragment }) => void;
  const promise = new Promise<{ currentOrganization: OrganizationContextFragment }>(
    (complete) => (resolve = complete),
  );
  return { resolve, promise };
}
describe('OrganizationContext', () => {
  const user = signal<{ id: string } | null>({ id: 'identity' });
  const request = vi.fn();
  beforeEach(() => {
    TestBed.resetTestingModule();
    user.set({ id: 'identity' });
    request.mockReset();
    identityRequests.invalidate();
    request.mockImplementation((document) =>
      document === MyOrganizationsDocument
        ? Promise.resolve({ myOrganizations: [] })
        : Promise.reject(new Error('Unexpected request')),
    );
    TestBed.configureTestingModule({
      providers: [
        OrganizationContext,
        { provide: AuthService, useValue: { user } },
        { provide: OrganizationApi, useValue: { query: request } },
        {
          provide: Router,
          useValue: { events: new Subject(), navigate: vi.fn().mockResolvedValue(true) },
        },
      ],
    });
  });
  it('aborts A and ignores its delayed result after switching to B', async () => {
    const context = TestBed.inject(OrganizationContext);
    const a = deferred();
    const b = deferred();
    request.mockReturnValueOnce(a.promise).mockReturnValueOnce(b.promise);
    const first = context.select('A');
    const signalA = context.scope()!.signal;
    const second = context.select('B');
    b.resolve({ currentOrganization: view('B', 'VIEWER') });
    await second;
    a.resolve({ currentOrganization: view('A', 'OWNER') });
    await expect(first).rejects.toThrow();
    expect(signalA.aborted).toBe(true);
    expect(context.view()?.organization.id).toBe('B');
    expect(context.can('org:member:manage')).toBe(false);
  });
  it('clears membership authority and pending scope when the identity changes', async () => {
    const context = TestBed.inject(OrganizationContext);
    request.mockResolvedValueOnce({ currentOrganization: view('A', 'OWNER') });
    await context.select('A');
    TestBed.tick();
    const previous = context.scope()!.signal;
    user.set({ id: 'another-identity' });
    TestBed.tick();
    expect(previous.aborted).toBe(true);
    expect(context.view()).toBeNull();
    expect(context.permissions()).toEqual([]);
  });

  it('rejects a delayed workspace result immediately when identity requests are reset', async () => {
    const context = TestBed.inject(OrganizationContext);
    const response = deferred();
    request.mockReturnValueOnce(response.promise);
    const pending = context.select('A');
    const rejected = expect(pending).rejects.toThrow();
    const scope = context.scope()!;
    identityRequests.invalidate();
    expect(scope.signal.aborted).toBe(true);
    expect(context.isCurrent(scope)).toBe(false);
    response.resolve({ currentOrganization: view('A', 'OWNER') });
    await rejected;
    expect(context.view()).toBeNull();
    expect(context.can('org:member:manage')).toBe(false);
  });

  it('removes an already loaded workspace when the server rejects its revoked access', async () => {
    const context = TestBed.inject(OrganizationContext);
    request.mockResolvedValueOnce({ currentOrganization: view('A', 'OWNER') });
    await context.select('A');
    const scope = context.scope()!;
    const denied = new CombinedError({
      graphQLErrors: [{ message: 'Access denied', extensions: { classification: 'FORBIDDEN' } }],
    });
    expect(context.handleFailure(scope, denied)).toBe(true);
    expect(scope.signal.aborted).toBe(true);
    expect(context.view()).toBeNull();
    expect(TestBed.inject(Router).navigate).toHaveBeenCalledWith(['/forbidden']);
  });

  it('classifies a delayed error from A as stale without clearing the selected B', async () => {
    const context = TestBed.inject(OrganizationContext);
    let reject!: (error: Error) => void;
    request.mockReturnValueOnce(new Promise((_resolve, fail) => (reject = fail)));
    const pending = context.select('A');
    const rejected = expect(pending).rejects.toThrow('inactive session or organization');
    request.mockResolvedValueOnce({ currentOrganization: view('B', 'VIEWER') });
    await context.select('B');
    reject(new Error('Access revoked in A'));
    await rejected;
    expect(context.view()?.organization.id).toBe('B');
    expect(context.scope()?.signal.aborted).toBe(false);
    expect(TestBed.inject(Router).navigate).not.toHaveBeenCalled();
  });
});
