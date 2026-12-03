import { describe, expect, it, vi } from 'vitest';
const { query } = vi.hoisted(() => ({ query: vi.fn() }));
vi.mock('../graphql/client', () => ({ gqlClient: { query } }));
import { AuthService } from './auth.service';

describe('AuthService identity boundary', () => {
  it('does not restore an identity when an earlier me request finishes after logout', async () => {
    let complete!: (value: unknown) => void;
    const result = new Promise((resolve) => (complete = resolve));
    query.mockReturnValue({ toPromise: () => result });
    const auth = new AuthService();
    const pending = auth.loadSession();
    auth.clearSession();
    complete({
      data: {
        me: {
          id: 'old-user',
          email: 'old@example.test',
          platformRoles: ['PLATFORM_ADMIN'],
          permissions: ['platform:user:manage'],
          emailVerified: true,
        },
      },
    });
    await pending;
    expect(auth.user()).toBeNull();
    expect(auth.loading()).toBe(false);
    expect(auth.hasPermission('platform:user:manage')).toBe(false);
    auth.ngOnDestroy();
  });

  it('keeps the newest session read when two me requests finish out of order', async () => {
    let first!: (value: unknown) => void;
    let second!: (value: unknown) => void;
    const oldResult = new Promise((resolve) => (first = resolve));
    const newResult = new Promise((resolve) => (second = resolve));
    query
      .mockReturnValueOnce({ toPromise: () => oldResult })
      .mockReturnValueOnce({ toPromise: () => newResult });
    const auth = new AuthService();
    const old = auth.loadSession();
    const current = auth.loadSession();
    second({
      data: {
        me: {
          id: 'new-user',
          email: 'new@example.test',
          platformRoles: [],
          permissions: [],
          emailVerified: true,
        },
      },
    });
    await current;
    first({
      data: {
        me: {
          id: 'old-user',
          email: 'old@example.test',
          platformRoles: ['PLATFORM_ADMIN'],
          permissions: ['platform:user:manage'],
          emailVerified: true,
        },
      },
    });
    await old;
    expect(auth.user()?.id).toBe('new-user');
    expect(auth.hasPermission('platform:user:manage')).toBe(false);
    auth.ngOnDestroy();
  });
});
