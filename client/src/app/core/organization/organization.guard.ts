import { inject } from '@angular/core';
import { Router, type CanActivateFn, type CanActivateChildFn } from '@angular/router';
import { OrganizationContext } from './organization-context';

export const organizationGuard: CanActivateFn = async (route) => {
  const context = inject(OrganizationContext);
  const router = inject(Router);
  const id = route.paramMap.get('organizationId');
  if (
    !id ||
    !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(id) ||
    route.paramMap.get('environment') !== 'sandbox'
  ) {
    context.clear();
    return router.createUrlTree(['/forbidden']);
  }
  try {
    await context.select(id.toLowerCase());
    return true;
  } catch {
    return router.createUrlTree(['/forbidden']);
  }
};

export const organizationPermissionGuard: CanActivateChildFn = (route) => {
  const context = inject(OrganizationContext);
  const router = inject(Router);
  const permission = route.data['permission'] as string | undefined;
  return context.view() && (!permission || context.can(permission))
    ? true
    : router.createUrlTree(['/forbidden']);
};
