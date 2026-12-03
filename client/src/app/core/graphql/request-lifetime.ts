export class StaleRequestError extends Error {
  constructor() {
    super('The request belongs to an inactive session or organization.');
  }
}

export class RequestLifetime {
  private controller = new AbortController();
  capture(): AbortSignal {
    return this.controller.signal;
  }
  invalidate(): void {
    this.controller.abort();
    this.controller = new AbortController();
  }
  isCurrent(signal: AbortSignal): boolean {
    return signal === this.controller.signal && !signal.aborted;
  }
  requireCurrent(signal: AbortSignal): void {
    if (!this.isCurrent(signal)) throw new StaleRequestError();
  }
}

/** Browser-tab local identity lifetime; no shared cache or active-org storage. */
export const identityRequests = new RequestLifetime();

export interface OrganizationScope {
  readonly organizationId: string;
  readonly environment: 'SANDBOX';
  readonly signal: AbortSignal;
}
