import { TestBed } from '@angular/core/testing';
import {
  Router,
  convertToParamMap,
  type ActivatedRouteSnapshot,
  type RouterStateSnapshot,
} from '@angular/router';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { routes } from '../../app.routes';
import { OrganizationContext } from './organization-context';
import { organizationGuard, organizationPermissionGuard } from './organization.guard';

describe('organization route guards', () => {
  const context = { select: vi.fn(), clear: vi.fn(), view: vi.fn(), can: vi.fn() };
  const denied = { to: 'forbidden' };
  const route = (environment: string) =>
    ({
      paramMap: convertToParamMap({
        organizationId: '10000000-0000-0000-0000-000000000001',
        environment,
      }),
    }) as ActivatedRouteSnapshot;
  beforeEach(() => {
    TestBed.resetTestingModule();
    vi.resetAllMocks();
    TestBed.configureTestingModule({
      providers: [
        { provide: OrganizationContext, useValue: context },
        { provide: Router, useValue: { createUrlTree: () => denied } },
      ],
    });
  });
  it('rejects unsupported environments before loading a membership', async () => {
    const result = await TestBed.runInInjectionContext(() =>
      organizationGuard(route('live'), {} as RouterStateSnapshot),
    );
    expect(result).toBe(denied);
    expect(context.select).not.toHaveBeenCalled();
    expect(context.clear).toHaveBeenCalled();
  });
  it('does not use a different organization or platform permission for a tenant page', () => {
    context.view.mockReturnValue({ membership: { role: 'VIEWER' } });
    context.can.mockReturnValue(false);
    const child = route('sandbox');
    child.data = { permission: 'org:member:read' };
    const result = TestBed.runInInjectionContext(() =>
      organizationPermissionGuard(child, {} as RouterStateSnapshot),
    );
    expect(result).toBe(denied);
    expect(context.can).toHaveBeenCalledWith('org:member:read');
  });

  it('permits organization readers to open help and denies access after membership is lost', () => {
    const shell = routes.find((entry) => entry.path === '');
    const workspace = shell?.children?.find(
      (entry) => entry.path === 'organizations/:organizationId/:environment',
    );
    const help = workspace?.children?.find((entry) => entry.path === 'help');
    expect(help?.data).toEqual({ permission: 'org:organization:read' });
    const child = route('sandbox');
    child.data = help!.data!;
    const check = () =>
      TestBed.runInInjectionContext(() =>
        organizationPermissionGuard(child, {} as RouterStateSnapshot),
      );

    context.can.mockImplementation((permission: string) => permission === 'org:organization:read');
    for (const role of ['VIEWER', 'OWNER']) {
      context.view.mockReturnValue({ membership: { role } });
      expect(check()).toBe(true);
    }
    context.view.mockReturnValue(null);
    expect(check()).toBe(denied);
  });
});
