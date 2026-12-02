export const PAGE_PERMISSIONS = {
  dashboard: ['dashboard:read'],
  wallets: ['wallet:manage:own', 'wallet:read:all'],
  payments: ['payment:read:own', 'payment:read:all', 'payment:manage:own'],
  transactions: ['transaction:read:own', 'transaction:read:all'],
  refunds: ['refund:read:own', 'refund:read:all'],
  users: ['platform:user:read'],
  providers: ['provider:read:own', 'provider:manage:all'],
  'admin/fees': ['fee:read', 'fee_rule:manage'],
  'admin/audit': ['audit:read:all'],
  'admin/routing': ['routing:read:all', 'routing:manage:all'],
} as const;

export function permissionsForLink(link: string): readonly string[] {
  const page = link.slice(1);
  return Object.hasOwn(PAGE_PERMISSIONS, page)
    ? PAGE_PERMISSIONS[page as keyof typeof PAGE_PERMISSIONS]
    : [];
}
