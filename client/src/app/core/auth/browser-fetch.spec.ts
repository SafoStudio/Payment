import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { identityRequests } from '../graphql/request-lifetime';
import { browserFetch } from './browser-fetch';

function token(value: string): Response {
  return new Response(JSON.stringify({ headerName: 'X-CSRF-TOKEN', token: value }));
}

describe('browser requests with a session CSRF token', () => {
  beforeEach(() => identityRequests.invalidate());
  afterEach(() => vi.unstubAllGlobals());

  it('shares bootstrap across parallel requests and preserves organization headers', async () => {
    const network = vi
      .fn()
      .mockResolvedValueOnce(token('session-token'))
      .mockResolvedValue(new Response(null, { status: 200 }));
    vi.stubGlobal('fetch', network);

    await Promise.all([
      browserFetch('/graphql', { method: 'POST', headers: { 'X-Organization-Id': 'org' } }),
      browserFetch('/webauthn/credentials/one', { method: 'DELETE' }),
    ]);

    expect(network.mock.calls.filter(([url]) => url === '/auth/csrf')).toHaveLength(1);
    const graph = network.mock.calls.find(([url]) => url === '/graphql');
    expect(graph?.[1].headers.get('X-Organization-Id')).toBe('org');
    for (const [, options] of network.mock.calls.slice(1)) {
      expect(options.headers.get('X-CSRF-TOKEN')).toBe('session-token');
      expect(options.redirect).toBe('error');
    }
  });

  it('drops a rejected token and only sends the next command when called again', async () => {
    const network = vi
      .fn()
      .mockResolvedValueOnce(token('old-token'))
      .mockResolvedValueOnce(
        new Response(null, { status: 403, headers: { 'X-CSRF-Rejected': '1' } }),
      )
      .mockResolvedValueOnce(token('new-token'))
      .mockResolvedValueOnce(new Response(null, { status: 200 }));
    vi.stubGlobal('fetch', network);

    const rejected = await browserFetch('/auth/logout', { method: 'POST' });
    expect(rejected.status).toBe(403);
    expect(network).toHaveBeenCalledTimes(2);

    await browserFetch('/auth/logout', { method: 'POST' });
    expect(network.mock.calls[3][1].headers.get('X-CSRF-TOKEN')).toBe('new-token');
  });

  it('discards a pending bootstrap on identity change and keeps the new session independent', async () => {
    let complete!: (response: Response) => void;
    const pendingBootstrap = new Promise<Response>((resolve) => (complete = resolve));
    const network = vi
      .fn()
      .mockReturnValueOnce(pendingBootstrap)
      .mockResolvedValueOnce(token('new-session'))
      .mockResolvedValueOnce(new Response(null, { status: 200 }));
    vi.stubGlobal('fetch', network);

    const abandoned = browserFetch('/auth/logout', { method: 'POST' });
    const rejected = expect(abandoned).rejects.toThrow('inactive session');
    identityRequests.invalidate();
    await browserFetch('/graphql', { method: 'POST' });
    complete(token('old-session'));
    await rejected;

    expect(network.mock.calls.map(([url]) => url)).toEqual([
      '/auth/csrf',
      '/auth/csrf',
      '/graphql',
    ]);
    expect(network.mock.calls[2][1].headers.get('X-CSRF-TOKEN')).toBe('new-session');
  });

  it('leaves safe reads alone and blocks cross-origin commands before loading a token', async () => {
    const network = vi.fn().mockResolvedValue(new Response(null, { status: 200 }));
    vi.stubGlobal('fetch', network);

    await browserFetch('/webauthn/credentials');
    await expect(
      browserFetch('https://outside.example.test/graphql', { method: 'POST' }),
    ).rejects.toThrow('application origin');

    expect(network.mock.calls.map(([url]) => url)).toEqual(['/webauthn/credentials']);
  });

  it('distinguishes a required fresh sign-in from a rejected CSRF token', async () => {
    const network = vi
      .fn()
      .mockResolvedValueOnce(token('current'))
      .mockResolvedValueOnce(
        new Response(null, { status: 403, headers: { 'X-Reauthentication-Required': '1' } }),
      )
      .mockResolvedValueOnce(new Response(null, { status: 200 }));
    vi.stubGlobal('fetch', network);

    await expect(
      browserFetch('/webauthn/register/options', { method: 'POST' }),
    ).rejects.toMatchObject({
      code: 'RECENT_AUTH_REQUIRED',
    });
    await browserFetch('/graphql', { method: 'POST' });

    expect(network.mock.calls.map(([url]) => url)).toEqual([
      '/auth/csrf',
      '/webauthn/register/options',
      '/graphql',
    ]);
  });
});
