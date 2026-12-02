export const PAGE_PERMISSIONS = {
  users: ['platform:user:read'],
} as const;

export function permissionsForLink(link: string): readonly string[] {
  const page = link.slice(1);
  return Object.hasOwn(PAGE_PERMISSIONS, page)
    ? PAGE_PERMISSIONS[page as keyof typeof PAGE_PERMISSIONS]
    : [];
}
