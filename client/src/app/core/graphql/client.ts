import { createClient, fetchExchange } from '@urql/core';
import { browserFetch } from '../auth/browser-fetch';

export const gqlClient = createClient({
  url: '/graphql',
  preferGetMethod: false,
  exchanges: [fetchExchange],
  fetch: browserFetch,
  fetchOptions: () => ({
    credentials: 'include',
    headers: { 'Content-Type': 'application/json' },
  }),
});
