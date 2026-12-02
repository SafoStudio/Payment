import { Injectable } from '@angular/core';
import { createClient, fetchExchange, type AnyVariables } from '@urql/core';
import type { TypedDocumentNode } from '@graphql-typed-document-node/core';

/** Each request carries its own scope and has no shared cache across organizations. */
@Injectable({ providedIn: 'root' })
export class OrganizationApi {
  private client(organizationId?: string) {
    return createClient({
      url: '/graphql',
      preferGetMethod: false,
      exchanges: [fetchExchange],
      fetchOptions: {
        credentials: 'include',
        headers: {
          'Content-Type': 'application/json',
          'X-Environment': 'SANDBOX',
          ...(organizationId ? { 'X-Organization-Id': organizationId } : {}),
        },
      },
    });
  }
  async query<T, V extends AnyVariables>(
    document: TypedDocumentNode<T, V>,
    variables: V,
    org?: string,
  ): Promise<T> {
    const result = await this.client(org).query(document, variables).toPromise();
    if (result.error) throw result.error;
    if (!result.data) throw new Error('No response received');
    return result.data;
  }
  async mutate<T, V extends AnyVariables>(
    document: TypedDocumentNode<T, V>,
    variables: V,
    org?: string,
  ): Promise<T> {
    const result = await this.client(org).mutation(document, variables).toPromise();
    if (result.error) throw result.error;
    if (!result.data) throw new Error('No response received');
    return result.data;
  }
}
