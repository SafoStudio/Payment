import { Routes } from '@angular/router';
import { authGuard } from '@core/auth/auth.guard';
import { permissionGuard } from '@core/auth/permission.guard';
import { PAGE_PERMISSIONS } from '@core/auth/page-permissions';
import {
  organizationGuard,
  organizationPermissionGuard,
} from '@core/organization/organization.guard';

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
    canActivateChild: [authGuard],
    children: [
      {
        path: 'organizations/:organizationId/:environment',
        canActivate: [organizationGuard],
        canActivateChild: [organizationPermissionGuard],
        runGuardsAndResolvers: 'always',
        loadComponent: () =>
          import('@features/organizations/organization-workspace.component').then(
            (m) => m.OrganizationWorkspaceComponent,
          ),
        children: [
          {
            path: 'payouts',
            data: { permission: 'org:payout:read' },
            loadComponent: () =>
              import('@features/treasury/treasury.page').then((m) => m.TreasuryPage),
          },
          {
            path: 'overview',
            data: { permission: 'org:organization:read' },
            loadComponent: () =>
              import('@features/organizations/organization-overview.page').then(
                (m) => m.OrganizationOverviewPage,
              ),
          },
          {
            path: 'members',
            data: { permission: 'org:member:read' },
            loadComponent: () =>
              import('@features/organizations/organization-members.page').then(
                (m) => m.OrganizationMembersPage,
              ),
          },
          {
            path: 'connections',
            data: { permission: 'org:provider_connection:read' },
            loadComponent: () =>
              import('@features/providers/connections.page').then((m) => m.ConnectionsPage),
          },
          {
            path: 'api-keys',
            data: { permission: 'org:api_key:read' },
            loadComponent: () =>
              import('@features/integrations/api-keys.page').then((m) => m.ApiKeysPage),
          },
          {
            path: 'webhooks',
            data: { permission: 'org:webhook:read' },
            loadComponent: () =>
              import('@features/integrations/webhooks.page').then((m) => m.WebhooksPage),
          },
          {
            path: 'payment-support',
            data: { permission: 'org:support_access:grant' },
            loadComponent: () =>
              import('@features/operations/tenant-payment-support.page').then(
                (m) => m.TenantPaymentSupportPage,
              ),
          },
          {
            path: 'help',
            data: { permission: 'org:organization:read' },
            loadComponent: () =>
              import('@features/organizations/organization-help.page').then(
                (m) => m.OrganizationHelpPage,
              ),
          },
          ...[
            { path: 'accounts', permission: 'org:ledger:read' },
            { path: 'fees', permission: 'org:fee:read' },
            { path: 'audit', permission: 'org:audit:read' },
            { path: 'notifications', permission: 'org:notification:read' },
          ].map((page) => ({
            path: page.path,
            data: { permission: page.permission, kind: page.path },
            loadComponent: () =>
              import('@features/organizations/organization-records.page').then(
                (m) => m.OrganizationRecordsPage,
              ),
          })),
          { path: '', redirectTo: 'overview', pathMatch: 'full' },
        ],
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
        path: 'platform/operations',
        canActivate: [
          permissionGuard([
            'platform:case:read',
            'platform:reconciliation:read',
            'platform:provider_account:manage',
          ]),
        ],
        loadComponent: () =>
          import('@features/operations/platform-operations.page').then(
            (m) => m.PlatformOperationsPage,
          ),
      },
      {
        path: 'platform/treasury',
        data: { platform: true },
        canActivate: [permissionGuard(['platform:treasury:read'])],
        loadComponent: () => import('@features/treasury/treasury.page').then((m) => m.TreasuryPage),
      },
      {
        path: 'organizations',
        loadComponent: () =>
          import('@features/organizations/organizations-directory.page').then(
            (m) => m.OrganizationsDirectoryPage,
          ),
      },
      {
        path: 'settings',
        loadComponent: () =>
          import('@features/settings/settings-page.component').then((m) => m.SettingsPageComponent),
      },
      {
        path: 'platform/users',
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
