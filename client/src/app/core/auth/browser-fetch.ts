import { identityRequests, StaleRequestError } from '../graphql/request-lifetime';
import { AppError } from '../graphql/error-handler';

const CSRF_HEADER = 'X-CSRF-TOKEN';
const SAFE_METHODS = new Set(['GET', 'HEAD', 'OPTIONS', 'TRACE']);

let cachedToken: { identity: AbortSignal; value: Promise<string> } | undefined;

function csrfToken(identity: AbortSignal): Promise<string> {
  if (cachedToken?.identity === identity) return cachedToken.value;

  const value: Promise<string> = fetch('/auth/csrf', {
    credentials: 'same-origin',
    cache: 'no-store',
    redirect: 'error',
    signal: identity,
  })
    .then(async (response) => {
      if (!response.ok) throw new Error('Unable to obtain a request security token.');
      const body: { headerName?: string; token?: string } = await response.json();
      if (body.headerName !== CSRF_HEADER || typeof body.token !== 'string' || !body.token)
        throw new Error('The server returned an invalid request security token.');
      return body.token;
    })
    .catch((error: unknown) => {
      if (cachedToken?.value === value) cachedToken = undefined;
      throw error;
    });
  cachedToken = { identity, value };
  return value;
}

/** Sends the session-bound CSRF token only to the application's origin. */
export async function browserFetch(
  input: RequestInfo | URL,
  options?: RequestInit,
): Promise<Response> {
  const request = input instanceof Request ? input : undefined;
  const method = (options?.method ?? request?.method ?? 'GET').toUpperCase();
  if (SAFE_METHODS.has(method)) return fetch(input, options);

  const origin = window.location.origin;
  const target = new URL(request?.url ?? String(input), origin);
  if (target.origin !== origin)
    throw new Error('Browser commands must use the application origin.');

  const identity = identityRequests.capture();
  const caller = options?.signal ?? request?.signal;
  const signal = caller && caller !== identity ? AbortSignal.any([identity, caller]) : identity;
  if (signal.aborted) throw new StaleRequestError();
  const token = csrfToken(identity);
  const headerValue = await token;
  if (signal.aborted) throw new StaleRequestError();

  const headers = new Headers(options?.headers ?? request?.headers);
  headers.set(CSRF_HEADER, headerValue);
  const response = await fetch(input, { ...options, headers, signal, redirect: 'error' });
  if (
    response.status === 403 &&
    response.headers.get('X-CSRF-Rejected') === '1' &&
    cachedToken?.value === token
  ) {
    cachedToken = undefined;
  }
  if (response.status === 403 && response.headers.get('X-Reauthentication-Required') === '1') {
    throw new AppError('FORBIDDEN', 'Sign in again to manage passkeys.', 'RECENT_AUTH_REQUIRED');
  }
  return response;
}
