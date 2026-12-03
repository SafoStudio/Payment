import type { AnyVariables, OperationResult, TypedDocumentNode } from '@urql/core';
import { gqlClient } from './client';
import { identityRequests } from './request-lifetime';

export async function queryFromNetwork<Data, Variables extends AnyVariables>(
  document: TypedDocumentNode<Data, Variables>,
  variables: Variables,
): Promise<Data> {
  const identity = identityRequests.capture();
  const result = await gqlClient
    .query(document, variables, {
      requestPolicy: 'network-only',
      fetchOptions: { credentials: 'include', signal: identity },
    })
    .toPromise();
  identityRequests.requireCurrent(identity);
  return readData(result);
}

export async function mutate<Data, Variables extends AnyVariables>(
  document: TypedDocumentNode<Data, Variables>,
  variables: Variables,
): Promise<Data> {
  const identity = identityRequests.capture();
  const result = await gqlClient
    .mutation(document, variables, {
      fetchOptions: { credentials: 'include', signal: identity },
    })
    .toPromise();
  identityRequests.requireCurrent(identity);
  return readData(result);
}

function readData<Data>(result: Pick<OperationResult<Data>, 'data' | 'error'>): Data {
  if (result.error) throw result.error;
  if (!result.data) throw new Error('The server returned no data.');
  return result.data;
}
