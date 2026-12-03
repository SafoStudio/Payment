import { TestBed } from '@angular/core/testing';
import { Router } from '@angular/router';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { OrganizationContext } from '@core/organization/organization-context';
import { StaleRequestError } from '@core/graphql/request-lifetime';
import { OrganizationWorkspaceComponent } from './organization-workspace.component';

class WorkspaceHarness extends OrganizationWorkspaceComponent {
  refreshAccess() {
    return this.refresh();
  }
}

describe('Workspace access refresh navigation', () => {
  const refresh = vi.fn();
  const scope = vi.fn();
  const navigate = vi.fn();
  beforeEach(() => {
    TestBed.resetTestingModule();
    refresh.mockReset();
    scope.mockReset().mockReturnValue(null);
    navigate.mockReset().mockResolvedValue(true);
    TestBed.configureTestingModule({
      providers: [
        { provide: OrganizationContext, useValue: { refresh, scope } },
        { provide: Router, useValue: { navigate } },
      ],
    });
  });

  it('does not redirect after a pending refresh is invalidated by switching organizations', async () => {
    let reject!: (error: Error) => void;
    refresh.mockReturnValueOnce(new Promise((_resolve, fail) => (reject = fail)));
    const workspace = TestBed.runInInjectionContext(() => new WorkspaceHarness());
    const pending = workspace.refreshAccess();
    scope.mockReturnValue({ organizationId: 'B' });
    reject(new StaleRequestError());
    await pending;
    expect(navigate).not.toHaveBeenCalled();
  });

  it('does not redirect to forbidden on logout while a refresh is pending', async () => {
    refresh.mockRejectedValueOnce(new StaleRequestError());
    const workspace = TestBed.runInInjectionContext(() => new WorkspaceHarness());
    await workspace.refreshAccess();
    expect(navigate).not.toHaveBeenCalled();
  });

  it('preserves a newer scope if it was selected before a refresh error was handled', async () => {
    refresh.mockRejectedValueOnce(new Error('Earlier access denied'));
    scope.mockReturnValue({ organizationId: 'B' });
    const workspace = TestBed.runInInjectionContext(() => new WorkspaceHarness());
    await workspace.refreshAccess();
    expect(navigate).not.toHaveBeenCalled();
  });

  it('redirects when the current organization fails its access refresh', async () => {
    refresh.mockRejectedValueOnce(new Error('Current access denied'));
    const workspace = TestBed.runInInjectionContext(() => new WorkspaceHarness());
    await workspace.refreshAccess();
    expect(navigate).toHaveBeenCalledWith(['/forbidden']);
  });
});
