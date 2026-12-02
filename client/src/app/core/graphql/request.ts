import type { AnyVariables, OperationResult, TypedDocumentNode } from '@urql/core';
import { gqlClient } from './client';

export async function queryFromNetwork<Data, Variables extends AnyVariables>(
  document: TypedDocumentNode<Data, Variables>,
  variables: Variables,
): Promise<Data> {
  return readData(
    await gqlClient.query(document, variables, { requestPolicy: 'network-only' }).toPromise(),
  );
}

export async function mutate<Data, Variables extends AnyVariables>(
  document: TypedDocumentNode<Data, Variables>,
  variables: Variables,
): Promise<Data> {
  return readData(await gqlClient.mutation(document, variables).toPromise());
}

function readData<Data>(result: Pick<OperationResult<Data>, 'data' | 'error'>): Data {
  if (result.error) throw result.error;
  if (!result.data) throw new Error('The server returned no data.');
  return result.data;
}
