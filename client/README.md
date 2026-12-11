# PSP Hub frontend

The Angular application serves merchant workspaces and platform operations. It uses urql with typed GraphQL documents and same-origin HTTP endpoints for browser authentication. English and Ukrainian are available, and the browser stores the selected language.

## Run locally

Follow the [root setup](../README.md) to start the development database and API. Use Node.js 24.15.0 or later in the 24.x line and the npm version in [package.json](package.json).

```sh
cd client
npm ci
npm start
```

Open `http://localhost:4200`. The [Angular proxy](proxy.conf.json) forwards `/graphql`, `/auth`, `/webauthn` and `/login` to port 8080. The [independent Docker application](../README.md#run-the-independent-application-in-docker) serves both the built frontend and API from `http://localhost:8088` by default. Use the configured hostname for passkeys and identity links.

## Pages

| Route | Purpose |
| --- | --- |
| `/auth`, `/passkey-enrollment`, `/settings` | Registration, sign-in, profile and passkeys. |
| `/verify-email`, `/forgot-password`, `/reset-password`, `/accept-invitation` | Verification, recovery and invitations. |
| `/organizations` | Organization directory and onboarding. |
| `/organizations/:organizationId/sandbox/*` | Overview, members, PSP connections, API keys, webhooks, accounts, fees, payouts, audit, notifications, payment support and Docs & FAQ. |
| `/platform/providers`, `/platform/treasury` | Platform provider configuration, settlement, reconciliation and treasury views. |
| `/platform/operations`, `/platform/users` | Payment timelines, sales holds, optional SANDBOX diagnostics and user administration. |

[app.routes.ts](src/app/app.routes.ts) defines the routes and guards. Organization navigation uses membership permissions, and platform navigation uses platform permissions. Backend authorization runs on each operation.

## Source layout

| Path | Responsibility |
| --- | --- |
| [core/auth](src/app/core/auth/) | Session state, browser authentication, CSRF headers and passkeys. |
| [core/organization](src/app/core/organization/) | Active membership, organization selection and guarded routes. |
| [core/graphql](src/app/core/graphql/) | GraphQL transport, typed operations, pagination and request lifetime. |
| [core/localization](src/app/core/localization/) | Language selection, translations and localized dates. |
| [features](src/app/features/) | Pages and application logic. |
| [layout](src/app/layout/) and [shared](src/app/shared/) | Shell, navigation, reusable controls and formatting. |

The frontend restores the session through `me`. The API client includes the session cookie and CSRF token when applicable. Organization requests carry `X-Organization-Id` and `X-Environment`. Changing scope or invalidating the session cancels requests tied to the previous scope. See the [backend architecture](../backend/ARCHITECTURE.md) for server-side checks.

## Build and GraphQL code generation

| Command | Purpose |
| --- | --- |
| `npm start` | Generate GraphQL artifacts and start the Angular dev server. |
| `npm run build` | Generate types, check lint and formatting, and build into `dist/`. |
| `npm run codegen` | Generate typed documents and schema types from local files. |
| `npm test` | Generate types and run the Angular unit tests. |

Keep operation documents in [core/graphql/operations](src/app/core/graphql/operations/) and schema definitions in the [backend SDL](../backend/src/main/resources/graphql/). [codegen.ts](codegen.ts) generates `schema-types.ts` and `documents.ts`. Import documents through `core/graphql/graphql.ts`.
