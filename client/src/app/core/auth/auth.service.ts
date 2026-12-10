import { Injectable, signal, computed, type OnDestroy } from '@angular/core';
import { startAuthentication, startRegistration } from '@simplewebauthn/browser';
import { gqlClient } from '../graphql/client';
import { MeDocument } from '../graphql/graphql';
import { AppError, toAppError } from '../graphql/error-handler';
import { identityRequests } from '../graphql/request-lifetime';
import { browserFetch } from './browser-fetch';

export interface AppUser {
  id: string;
  email: string;
  platformRoles: string[];
  emailVerified: boolean;
  permissions: string[];
  hasPasskey: boolean;
}

@Injectable({ providedIn: 'root' })
export class AuthService implements OnDestroy {
  private sessionRead = 0;
  private readonly sessionChannel =
    typeof window !== 'undefined' && typeof window.BroadcastChannel === 'function'
      ? new window.BroadcastChannel('psp-hub-identity')
      : null;
  constructor() {
    if (this.sessionChannel)
      this.sessionChannel.onmessage = (event) => {
        if (event.data === 'reset') this.clearSession(false);
      };
  }
  ngOnDestroy(): void {
    this.sessionChannel?.close();
  }
  private readonly _user = signal<AppUser | null>(null);
  private readonly _loading = signal(true);
  private readonly _lastError = signal<AppError | null>(null);

  readonly user = this._user.asReadonly();
  readonly loading = this._loading.asReadonly();
  readonly lastError = this._lastError.asReadonly();

  readonly isAuthenticated = computed(() => this._user() !== null);

  hasPermission(code: string): boolean {
    return this._user()?.permissions.includes(code) ?? false;
  }

  hasAnyPermission(codes: string[]): boolean {
    const user = this._user();
    if (!user) return false;
    return codes.some((c) => user.permissions.includes(c));
  }

  hasRole(code: string): boolean {
    return this._user()?.platformRoles.includes(code) ?? false;
  }

  async loadSession(): Promise<void> {
    const read = ++this.sessionRead;
    const identity = identityRequests.capture();
    this._loading.set(true);
    this._lastError.set(null);

    try {
      const result = await gqlClient
        .query(
          MeDocument,
          {},
          {
            requestPolicy: 'network-only',
            fetchOptions: { credentials: 'include', signal: identity },
          },
        )
        .toPromise();

      if (read !== this.sessionRead || !identityRequests.isCurrent(identity)) return;

      if (result.error) {
        const appError = toAppError(result.error);
        this.clearSession();
        if (appError.type !== 'UNAUTHENTICATED') {
          this._lastError.set(appError);
        }
      } else if (result.data?.me) {
        if (this._user() && this._user()?.id !== result.data.me.id) this.clearSession();
        this._user.set({
          id: result.data.me.id,
          email: result.data.me.email,
          platformRoles: result.data.me.platformRoles,
          emailVerified: result.data.me.emailVerified,
          permissions: result.data.me.permissions,
          hasPasskey: result.data.me.hasPasskey ?? false,
        });
      } else {
        this.clearSession();
      }
    } catch (e) {
      if (read !== this.sessionRead || !identityRequests.isCurrent(identity)) return;
      // Network/transport error before urql wraps it into result.error.
      // Treat as unauthenticated view but surface as error to callers that care.
      this.clearSession();
      this._lastError.set(toAppError(e));
    } finally {
      if (read === this.sessionRead && identityRequests.isCurrent(identity))
        this._loading.set(false);
    }
  }

  async loginWithPasskey(email: string): Promise<void> {
    this.clearSession();
    const identity = identityRequests.capture();
    const optionsResponse = await browserFetch('/webauthn/authenticate/options', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      credentials: 'include',
      signal: identity,
      body: JSON.stringify({ username: email }),
    });

    if (!optionsResponse.ok) {
      const body = await optionsResponse.json().catch(() => ({}));
      const message = typeof body?.error === 'string' ? body.error : 'Passkey login failed';
      throw new AppError('UNAUTHENTICATED', message);
    }

    const optionsJSON = await optionsResponse.json();
    identityRequests.requireCurrent(identity);

    let credential;
    try {
      credential = await startAuthentication({ optionsJSON });
    } catch (e) {
      const message = e instanceof Error ? e.message : 'Passkey authentication cancelled';
      throw new AppError('UNAUTHENTICATED', message);
    }

    const payload = {
      ...credential,
      clientExtensionResults: undefined,
      response: {
        ...credential.response,
        transports: undefined,
      },
    };

    identityRequests.requireCurrent(identity);

    const verifyResponse = await browserFetch('/login/webauthn', {
      signal: identity,
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      credentials: 'include',
      body: JSON.stringify(payload),
    });

    if (!verifyResponse.ok) {
      const body = await verifyResponse.json().catch(() => ({}));
      const message = typeof body?.error === 'string' ? body.error : 'Passkey verification failed';
      throw new AppError('UNAUTHENTICATED', message);
    }

    identityRequests.requireCurrent(identity);
    await this.completeLogin(identity);
  }

  async enrollPasskey(): Promise<void> {
    const identity = identityRequests.capture();
    const optionsResponse = await browserFetch('/webauthn/register/options', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      credentials: 'include',
      signal: identity,
    });

    if (!optionsResponse.ok) {
      const body = await optionsResponse.json().catch(() => ({}));
      const message =
        typeof body?.error === 'string' ? body.error : 'Failed to get registration options';
      throw new AppError('UNKNOWN', message);
    }

    const optionsJSON = await optionsResponse.json();
    identityRequests.requireCurrent(identity);

    let credential;
    try {
      credential = await startRegistration({ optionsJSON });
    } catch (e) {
      const message = e instanceof Error ? e.message : 'Passkey registration cancelled';
      throw new AppError('UNKNOWN', message);
    }

    identityRequests.requireCurrent(identity);
    const verifyResponse = await browserFetch('/webauthn/register', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      credentials: 'include',
      signal: identity,
      body: JSON.stringify({
        publicKey: {
          credential: credential,
          label: 'My Passkey',
        },
      }),
    });

    if (!verifyResponse.ok) {
      const body = await verifyResponse.json().catch(() => ({}));
      const message = typeof body?.error === 'string' ? body.error : 'Passkey registration failed';
      throw new AppError('UNKNOWN', message);
    }

    identityRequests.requireCurrent(identity);
    await browserFetch('/auth/passkey-enrolled', {
      method: 'POST',
      credentials: 'include',
      signal: identity,
    });
    identityRequests.requireCurrent(identity);
    await this.loadSession();
    identityRequests.requireCurrent(identity);
  }

  async loginWithPassword(email: string, password: string): Promise<void> {
    this.clearSession();
    const identity = identityRequests.capture();
    const response = await browserFetch('/auth/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      credentials: 'include',
      signal: identity,
      body: JSON.stringify({ email, password }),
    });

    if (!response.ok) {
      const body = await response.json().catch(() => ({}));
      const message = typeof body?.error === 'string' ? body.error : 'Login failed';
      throw new AppError(response.status === 401 ? 'UNAUTHENTICATED' : 'UNKNOWN', message);
    }

    identityRequests.requireCurrent(identity);
    await this.completeLogin(identity);
  }

  async completeLogin(identity: AbortSignal): Promise<void> {
    identityRequests.requireCurrent(identity);
    // The shared session cookie has changed. Invalidate reads started in other
    // tabs between the login's initial reset and the server's response.
    this.clearSession();
    const authenticatedIdentity = identityRequests.capture();
    await this.loadSession();
    identityRequests.requireCurrent(authenticatedIdentity);
  }

  async logout(): Promise<void> {
    this.clearSession();
    const identity = identityRequests.capture();
    await browserFetch('/auth/logout', {
      method: 'POST',
      credentials: 'include',
      signal: identity,
    }).catch(() => undefined);
    if (identityRequests.isCurrent(identity)) this.clearSession();
  }

  clearSession(broadcast = true): void {
    this.sessionRead++;
    if (broadcast) this.sessionChannel?.postMessage('reset');
    identityRequests.invalidate();
    this._user.set(null);
    this._lastError.set(null);
    this._loading.set(false);
  }
}
