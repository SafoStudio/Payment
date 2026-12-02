# Payment Platform Frontend

The Angular single-page application provides identity, organizations, membership management and platform user administration during the financial cutover. It sends typed queries and mutations to Spring GraphQL and uses Spring Security HTTP endpoints for sign-in and passkey management.

## Local development

Use a Node.js version that satisfies the Angular requirements in `package-lock.json`, such as 24.15.0 or later in the 24.x line. The client declares npm 11.12.1 in `package.json`. Set up the database and run the API using the [root setup guide](../README.md#local-setup).

```sh
cd client
npm ci
npm start
```

Open `http://localhost:4200`. The Angular dev server forwards `/graphql`, `/auth`, `/webauthn`, and `/login` to `http://localhost:8080` using [proxy.conf.json](proxy.conf.json).

| Command | Purpose |
| --- | --- |
| `npm ci` | Install the dependencies recorded in the lockfile. |
| `npm start` | Generate GraphQL files and start the Angular dev server. |
| `npm run build` | Generate GraphQL files and build the application into `dist/`. |
| `npm run codegen` | Regenerate TypeScript types and typed GraphQL documents. |
| `npm run watch` | Build incrementally in development mode. Run codegen before the first invocation. |
| `npm test` | Run the configured Angular unit-test builder. |

When serving the built application, configure the web server to return `index.html` for SPA routes and forward API and authentication requests to the backend. The frontend uses relative URLs. Angular applies `proxy.conf.json` only to the dev server. For passkeys on a different domain, update the backend's WebAuthn relying party ID and allowed origins for that deployment.

## Source layout

| Path | Contents |
| --- | --- |
| [src/app/app.routes.ts](src/app/app.routes.ts) | Lazy-loaded pages, route guards, and redirects. |
| [src/app/core/auth/](src/app/core/auth/) | Session state, sign-in, WebAuthn, and permission checks. |
| [src/app/core/graphql/](src/app/core/graphql/) | urql client, shared error handling, GraphQL operations, and generated types. |
| [src/app/core/theme/](src/app/core/theme/) | Theme preferences. |
| [src/app/features/](src/app/features/) | Feature pages and their application logic. |
| [src/app/layout/](src/app/layout/) | Application shell, header, navigation, and user menu. |
| [src/app/shared/](src/app/shared/) | Shared form components and utilities for formatting dates, amounts, and statuses. |

The Angular router composes lazy feature pages and the shell. Feature pages use `core` for authentication and GraphQL, and `shared` for UI building blocks. Page guards and desktop and mobile navigation use the same [page permission definitions](src/app/core/auth/page-permissions.ts). Navigation filters protected links by the permissions of their destination.

## Routes

| Route | Purpose |
| --- | --- |
| `/auth`, `/passkey-enrollment` | Registration, sign-in and passkey setup |
| `/verify-email`, `/forgot-password`, `/reset-password`, `/accept-invitation` | Identity and invitation links |
| `/organizations` | Organization onboarding, membership and invitations |
| `/settings` | Profile and authentication settings |
| `/users`, `/users/:id` | Platform users, requiring platform permissions |

Financial pages and operations from the personal-wallet model have been removed. Their tenant/platform replacements are introduced with the account and cabinet cutover. Generated GraphQL files are rebuilt from the current SDL by codegen.

## Sessions and passkeys

`AuthService` loads the current user, roles, and permissions with the GraphQL `me` query. Password sign-in and sign-out use `/auth/login` and `/auth/logout`. Both urql and authentication requests include cookies through `credentials: 'include'`.

For passkeys, the client fetches options from the WebAuthn endpoints, invokes the browser through SimpleWebAuthn, and sends the response to the backend. Open the local application at `http://localhost:4200` because the backend uses `localhost` as its relying party ID.

`authGuard` waits for the session check and redirects unauthenticated users to `/auth`. `permissionGuard` checks the permissions required by a route. The backend enforces permissions for GraphQL operations and access to data.

## Updating GraphQL operations

1. Update the [backend GraphQL schema](../backend/src/main/resources/graphql/) if the operation requires a change to the API contract.
2. Add or update the document in [core/graphql/operations/](src/app/core/graphql/operations/).
3. Run `npm run codegen` from `client/`. [codegen.ts](codegen.ts) reads the local schema and generates `schema-types.ts` and `documents.ts` in `core/graphql/`. Code generation works directly from the files in both modules.
4. Import the typed document from `documents.ts` and run `npm run build` to check the contract and compile the frontend.

If codegen cannot find the schema, check that `backend/` is next to `client/` and that you ran the command from `client/`. For proxy errors, check that the backend is listening on port 8080.

