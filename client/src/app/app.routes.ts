import { Routes } from '@angular/router';
import { authGuard } from '@core/auth/auth.guard';
import { permissionGuard } from '@core/auth/permission.guard';
import { PAGE_PERMISSIONS } from '@core/auth/page-permissions';

export const routes: Routes = [
  ...['verify-email', 'forgot-password', 'reset-password', 'accept-invitation'].map((path) => ({
    path,
    loadComponent: () =>
      import('@features/auth/identity-link.page').then((m) => m.IdentityLinkPage),
  })),
  {
    path: 'auth',
    loadComponent: () =>
      import('@features/auth/auth-page/auth-page.component').then((m) => m.AuthPageComponent),
  },
  {
    path: 'passkey-enrollment',
    canActivate: [authGuard],
    loadComponent: () =>
      import('@features/auth/passkey-enrollment/passkey-enrollment.page').then(
        (m) => m.PasskeyEnrollmentPage,
      ),
  },
  {
    path: 'forbidden',
    loadComponent: () =>
      import('@features/auth/forbidden/forbidden.page').then((m) => m.ForbiddenPage),
  },
  {
    path: '',
    canActivate: [authGuard],
    loadComponent: () => import('@layout/shell/shell.component').then((m) => m.ShellComponent),
    children: [
      {
        path: 'organizations/:organizationId/connections',
        loadComponent: () =>
          import('@features/providers/connections.page').then((m) => m.ConnectionsPage),
      },
      {
        path: 'platform/providers',
        canActivate: [permissionGuard(['platform:provider_account:read'])],
        loadComponent: () =>
          import('@features/providers/platform-providers.page').then(
            (m) => m.PlatformProvidersPage,
          ),
      },
      {
        path: 'organizations',
        loadComponent: () =>
          import('@features/organizations/organizations-page.component').then(
            (m) => m.OrganizationsPageComponent,
          ),
      },
      {
        path: 'settings',
        loadComponent: () =>
          import('@features/settings/settings-page.component').then((m) => m.SettingsPageComponent),
      },
      {
        path: 'users',
        canActivate: [permissionGuard(PAGE_PERMISSIONS.users)],
        children: [
          {
            path: '',
            loadComponent: () =>
              import('@features/users/users-page.component').then((m) => m.UsersPageComponent),
          },
          {
            path: ':id',
            loadComponent: () =>
              import('@features/users/user-detail/user-detail-page.component').then(
                (m) => m.UserDetailPageComponent,
              ),
          },
        ],
      },
      { path: 'dashboard', redirectTo: 'organizations', pathMatch: 'full' },
      { path: '', redirectTo: 'organizations', pathMatch: 'full' },
    ],
  },
  { path: '**', redirectTo: '' },
];
