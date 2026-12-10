export interface NavLink {
  label: string;
  link: string;
  external?: boolean;
}

export interface NavSection {
  title: string;
  hideTitle?: boolean;
  links: NavLink[];
}

export interface NavItem {
  id: string;
  label: string;
  icon: string;
  permissions?: readonly string[];
  link?: string;
  sections?: NavSection[];
}

export const NAV_ITEMS: readonly NavItem[] = [
  {
    id: 'payment-operations',
    label: 'Payment operations',
    icon: '≡',
    permissions: [
      'platform:case:read',
      'platform:reconciliation:read',
      'platform:provider_account:manage',
    ],
    link: '/platform/operations',
  },
  {
    id: 'treasury',
    label: 'Treasury & reconciliation',
    icon: '¤',
    permissions: ['platform:treasury:read'],
    link: '/platform/treasury',
  },
  { id: 'organizations', label: 'Organizations', icon: '▦', link: '/organizations' },
  {
    id: 'platform-providers',
    label: 'Platform PSP accounts',
    icon: '▤',
    permissions: ['platform:provider_account:read'],
    link: '/platform/providers',
  },
  {
    id: 'users',
    label: 'Platform users',
    icon: '♙',
    permissions: ['platform:user:read'],
    link: '/platform/users',
  },
  { id: 'settings', label: 'Settings', icon: '⚙', link: '/settings' },
];
