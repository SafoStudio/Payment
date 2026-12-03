import { TestBed } from '@angular/core/testing';
import {
  Router,
  convertToParamMap,
  type ActivatedRouteSnapshot,
  type RouterStateSnapshot,
} from '@angular/router';
import { beforeEach, describe, expect, it, vi } from 'vitest';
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
    const child = { data: { permission: 'org:member:read' } } as ActivatedRouteSnapshot;
    const result = TestBed.runInInjectionContext(() =>
      organizationPermissionGuard(child, {} as RouterStateSnapshot),
    );
    expect(result).toBe(denied);
    expect(context.can).toHaveBeenCalledWith('org:member:read');
  });
});
