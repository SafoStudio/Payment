import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
const { query, startRegistration } = vi.hoisted(() => ({
  query: vi.fn(),
  startRegistration: vi.fn(),
}));
vi.mock('@simplewebauthn/browser', () => ({
  startAuthentication: vi.fn(),
  startRegistration,
}));
import { identityRequests } from '../graphql/request-lifetime';
import { gqlClient } from '../graphql/client';
import { AuthService } from './auth.service';

class SessionChannel {
  onmessage: ((event: MessageEvent) => void) | null = null;
  postMessage = vi.fn();
  close = vi.fn();
}

function csrfResponse(): Response {
  return new Response(JSON.stringify({ headerName: 'X-CSRF-TOKEN', token: 'test-token' }));
}

describe('AuthService identity boundary', () => {
  const channels: SessionChannel[] = [];
  beforeEach(() => {
    query.mockReset();
    vi.spyOn(gqlClient, 'query').mockImplementation(query);
    startRegistration.mockReset();
    identityRequests.invalidate();
    channels.length = 0;
    vi.stubGlobal(
      'BroadcastChannel',
      class extends SessionChannel {
        constructor() {
          super();
          channels.push(this);
        }
      },
    );
  });
  afterEach(() => {
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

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

  it('invalidates interim reads and broadcasts again after the login cookie changes', async () => {
    let complete!: (response: Response) => void;
    const fetch = vi
      .fn()
      .mockResolvedValueOnce(csrfResponse())
      .mockImplementationOnce(() => new Promise<Response>((resolve) => (complete = resolve)));
    vi.stubGlobal('fetch', fetch);
    query.mockReturnValue({
      toPromise: async () => ({
        data: {
          me: {
            id: 'new-user',
            email: 'new@example.test',
            platformRoles: [],
            permissions: [],
            emailVerified: true,
          },
        },
      }),
    });
    const auth = new AuthService();
    const pending = auth.loginWithPassword('new@example.test', 'password');
    const interim = identityRequests.capture();
    expect(channels[0].postMessage).toHaveBeenCalledTimes(1);
    await vi.waitFor(() => expect(fetch).toHaveBeenCalledTimes(2));
    complete(new Response(null, { status: 200 }));
    await pending;
    expect(interim.aborted).toBe(true);
    expect(channels[0].postMessage.mock.calls).toEqual([['reset'], ['reset']]);
    expect(auth.user()?.id).toBe('new-user');
    auth.ngOnDestroy();
  });

  it('does not broadcast a reset when another tab merely loads its session', async () => {
    query.mockReturnValue({
      toPromise: async () => ({
        data: {
          me: {
            id: 'same-user',
            email: 'same@example.test',
            platformRoles: [],
            permissions: [],
            emailVerified: true,
          },
        },
      }),
    });
    const auth = new AuthService();
    await auth.loadSession();
    expect(channels[0].postMessage).not.toHaveBeenCalled();
    const active = identityRequests.capture();
    channels[0].onmessage?.({ data: 'reset' } as MessageEvent);
    expect(active.aborted).toBe(true);
    expect(auth.user()).toBeNull();
    expect(channels[0].postMessage).not.toHaveBeenCalled();
    auth.ngOnDestroy();
  });

  it('does not submit an old passkey credential after the identity is reset', async () => {
    let complete!: (credential: unknown) => void;
    startRegistration.mockReturnValue(new Promise((resolve) => (complete = resolve)));
    const fetch = vi
      .fn()
      .mockResolvedValueOnce(csrfResponse())
      .mockResolvedValueOnce(new Response('{}', { status: 200 }));
    vi.stubGlobal('fetch', fetch);
    const auth = new AuthService();
    const pending = auth.enrollPasskey();
    const rejected = expect(pending).rejects.toThrow('inactive session');
    await vi.waitFor(() => expect(startRegistration).toHaveBeenCalledOnce());
    const enrollmentIdentity = identityRequests.capture();
    auth.clearSession();
    complete({ id: 'old-credential' });
    await rejected;
    expect(enrollmentIdentity.aborted).toBe(true);
    expect(fetch).toHaveBeenCalledTimes(2);
    expect(fetch).toHaveBeenCalledWith(
      '/webauthn/register/options',
      expect.objectContaining({ signal: enrollmentIdentity }),
    );
    expect(query).not.toHaveBeenCalled();
    auth.ngOnDestroy();
  });

  it('does not mark a new identity enrolled after an old verification response arrives', async () => {
    let complete!: (response: Response) => void;
    startRegistration.mockResolvedValue({ id: 'old-credential' });
    const fetch = vi
      .fn()
      .mockResolvedValueOnce(csrfResponse())
      .mockResolvedValueOnce(new Response('{}', { status: 200 }))
      .mockImplementationOnce(() => new Promise<Response>((resolve) => (complete = resolve)));
    vi.stubGlobal('fetch', fetch);
    const auth = new AuthService();
    const pending = auth.enrollPasskey();
    const rejected = expect(pending).rejects.toThrow('inactive session');
    await vi.waitFor(() => expect(fetch).toHaveBeenCalledTimes(3));
    auth.clearSession();
    complete(new Response(null, { status: 200 }));
    await rejected;
    expect(fetch).toHaveBeenCalledTimes(3);
    expect(query).not.toHaveBeenCalled();
    auth.ngOnDestroy();
  });

  it('invalidates interim session reads after logout finishes on the server', async () => {
    let complete!: (response: Response) => void;
    const fetch = vi
      .fn()
      .mockResolvedValueOnce(csrfResponse())
      .mockImplementationOnce(() => new Promise<Response>((resolve) => (complete = resolve)));
    vi.stubGlobal('fetch', fetch);
    const auth = new AuthService();
    const pending = auth.logout();
    const interim = identityRequests.capture();
    await vi.waitFor(() => expect(fetch).toHaveBeenCalledTimes(2));
    complete(new Response(null, { status: 200 }));
    await pending;
    expect(interim.aborted).toBe(true);
    expect(channels[0].postMessage.mock.calls).toEqual([['reset'], ['reset']]);
    auth.ngOnDestroy();
  });

  it('does not finish an earlier login after its session read was reset', async () => {
    let complete!: (value: unknown) => void;
    query.mockReturnValue({
      toPromise: () => new Promise((resolve) => (complete = resolve)),
    });
    const auth = new AuthService();
    const pending = auth.completeLogin(identityRequests.capture());
    const rejected = expect(pending).rejects.toThrow('inactive session');
    auth.clearSession();
    complete({ data: { me: null } });
    await rejected;
    expect(auth.user()).toBeNull();
    auth.ngOnDestroy();
  });
});
