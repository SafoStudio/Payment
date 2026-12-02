import { createClient, fetchExchange } from '@urql/core';

export const gqlClient = createClient({
  url: '/graphql',
  preferGetMethod: false,
  exchanges: [fetchExchange],
  fetchOptions: () => ({
    credentials: 'include',
    headers: { 'Content-Type': 'application/json' },
  }),
});
