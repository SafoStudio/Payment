import { Injectable } from '@angular/core';
import { createClient, fetchExchange, type AnyVariables } from '@urql/core';
import type { TypedDocumentNode } from '@graphql-typed-document-node/core';
import { browserFetch } from '../auth/browser-fetch';
import { identityRequests, StaleRequestError, type OrganizationScope } from './request-lifetime';

/** Each request carries its own scope and has no shared cache across organizations. */
@Injectable({ providedIn: 'root' })
export class OrganizationApi {
  private client(signal: AbortSignal, scope?: OrganizationScope) {
    return createClient({
      url: '/graphql',
      preferGetMethod: false,
      exchanges: [fetchExchange],
      fetch: browserFetch,
      fetchOptions: {
        credentials: 'include',
        signal,
        headers: {
          'Content-Type': 'application/json',
          ...(scope
            ? { 'X-Organization-Id': scope.organizationId, 'X-Environment': scope.environment }
            : {}),
        },
      },
    });
  }
  async query<T, V extends AnyVariables>(
    document: TypedDocumentNode<T, V>,
    variables: V,
    scope?: OrganizationScope,
  ): Promise<T> {
    const identity = identityRequests.capture();
    const signal = scope ? AbortSignal.any([identity, scope.signal]) : identity;
    if (signal.aborted) throw new StaleRequestError();
    const result = await this.client(signal, scope).query(document, variables).toPromise();
    identityRequests.requireCurrent(identity);
    if (signal.aborted) throw new StaleRequestError();
    if (result.error) throw result.error;
    if (!result.data) throw new Error('No response received');
    return result.data;
  }
  async mutate<T, V extends AnyVariables>(
    document: TypedDocumentNode<T, V>,
    variables: V,
    scope?: OrganizationScope,
  ): Promise<T> {
    const identity = identityRequests.capture();
    const signal = scope ? AbortSignal.any([identity, scope.signal]) : identity;
    if (signal.aborted) throw new StaleRequestError();
    const result = await this.client(signal, scope).mutation(document, variables).toPromise();
    identityRequests.requireCurrent(identity);
    if (signal.aborted) throw new StaleRequestError();
    if (result.error) throw result.error;
    if (!result.data) throw new Error('No response received');
    return result.data;
  }
}
