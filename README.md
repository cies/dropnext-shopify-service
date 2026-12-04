DropNext Shopify Service
========================

The DSS is a stateless service that bridges retailers' Shopify stores to the DropNext platform
([`dropnext-monolith`](../dropnext-monolith)):

* the OAuth install of the DropNext Shopify app,
* the product and order webhooks, mirrored to the monolith,
* shipments and tracking updates from the monolith, written to Shopify as fulfillments and fulfillment events.

This README is the human quick-start.
How the service works inside (the webhook flow, the routes the monolith calls, budgets, error handling, logging)
is described in [`CLAUDE.md`](./CLAUDE.md) and the files it links to.


### The stack

* [Kotlin](https://kotlinlang.org) on the JVM.
* [Ktor](https://ktor.io/): the HTTP server (CIO engine) and the HTTP client (OkHttp engine).
  Kotlin's de facto standard Graphql client builds on Ktor, which is the main reason this service is not part of the
  monolith (which builds on `http4k`).
* [graphql-kotlin](https://github.com/ExpediaGroup/graphql-kotlin): a Graphql client typed at compile time.
  The operations live as `*.graphql` files in `src/resources/`, and a Gradle plugin generates Kotlin classes from them,
  so a schema change fails the build instead of a request.
* [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization): JSON without reflection.
* [openapi-generator](https://github.com/OpenAPITools/openapi-generator): the monolith contract's DTOs, generated from
  the checked-in [`monolith-dss-openapi.json`](./src/resources/monolith-dss-openapi.json).
* [Konsist](https://docs.konsist.lemonappdev.com/): architecture tests for the package layering and the house rules.


### Project goals

* A thin, stateless bridge: no database, no sessions.
  The only state is an in-memory cache of per-shop Admin tokens, for which the monolith is the durable store.
* An architecture you can follow by Ctrl-clicking.
* Quick developer cycles: fast recompiles, few dependencies.
* No JVM reflection in our own code, as `ArchitectureTest` enforces.
  This holds for our code only, not for every library:
  graphql-kotlin pulls in `kotlin-reflect` and has it on the runtime classpath.
* Configuration through environment variables (12-factor).
* Tests use fakes, not mocks (see [`.claude/rules/tests.md`](.claude/rules/tests.md)).


### Code map

All Kotlin lives under `src/dropnext/dss/`: the build sets `srcDir("src")` to skip Maven's `src/main/kotlin/` prefix.
[`ArchitectureTest`](test/dropnext/dss/ArchitectureTest.kt) enforces the layer rules.

| Package | Role |
| ------- | ---- |
| [`app.kt`](src/dropnext/dss/app.kt) | `main`: reads the configuration, builds the dependency graph and starts Ktor. |
| [`dssModule.kt`](src/dropnext/dss/dssModule.kt) | The one composition root: the plugins and every route family. `main` and the request → response tests both install it. |
| [`dependencies.kt`](src/dropnext/dss/dependencies.kt) | Builds `DssDependencies`, the whole object graph; tests override single collaborators. |
| [`boot/`](src/dropnext/dss/boot) | What the process starts with: `config/` (`Config.from(env)` and the `.env` reader) and `warmup/` (the warm-up before taking traffic, and the readiness flag `/health` reads). |
| [`path/`](src/dropnext/dss/path) | `Paths`: every inbound path. |
| [`domain/`](src/dropnext/dss/domain) | The vocabulary every layer shares; it depends on nothing of ours. `fulfillment/` holds the pure shipment ↔ fulfillment-order logic. |
| [`mapper/`](src/dropnext/dss/mapper) | Shopify snapshot → monolith contract DTO. |
| [`workflow/`](src/dropnext/dss/workflow) | Multi-step orchestration over the services: the install, the order and product sync, the shipment and tracking sync, the webhook registration. |
| [`handler/`](src/dropnext/dss/handler) | Ktor handlers: resolve the shop, call a workflow, map its answer to a response. |
| [`routing/`](src/dropnext/dss/routing) | Route bindings, one `Route.*Routes(handlers)` per handler family. |
| [`presentation/`](src/dropnext/dss/presentation) | The install page: a report in, HTML out. |
| [`lib/shopify/`](src/dropnext/dss/lib/shopify) | Shopify primitives: GIDs, OAuth (`ShopifyOAuthService`, `OutBoundShopifyOAuthPaths`), webhook HMAC and parsers, `ShopifyGraphqlService` and its factory, the token store. |
| [`lib/monolith/`](src/dropnext/dss/lib/monolith) | The monolith client (`MonolithService`, `HttpMonolithService`), its error parsing, and `drift/`, the contract-copy comparison the build runs. |
| [`lib/json/`](src/dropnext/dss/lib/json) | The three JSON configurations: `AppJson`, `MonolithJson` and `ContractJson`. |
| [`lib/ktor/`](src/dropnext/dss/lib/ktor) | Ktor glue: one `install*` function per plugin, `DssError`, and the HTTP client builders. |
| [`lib/crypto/`](src/dropnext/dss/lib/crypto), [`lib/slf4j/`](src/dropnext/dss/lib/slf4j), [`lib/logflare/`](src/dropnext/dss/lib/logflare) | HMAC and constant-time compare; the MDC keys shared with the monolith; shipping logs to Logflare. |
| `src/resources/` | The `.graphql` operations, `logback.xml` and `monolith-dss-openapi.json`. |
| `src/graphql-schema/` | The committed Shopify Admin schema. |


### Running the project for development

1. Copy `.env.example` to `.env` and fill it in.
   The app reads `.env` itself, layered over the process environment.
2. Expose the server over HTTPS (for example with [ngrok](https://ngrok.com/)) and set `DSS_BASE_URL` to that origin,
   without a trailing slash.
   Shopify requires HTTPS for the OAuth and webhook callbacks.
3. Run `./gradlew run`.
4. Open `http://localhost:8080/install?shop=your-dev-store.myshopify.com` to start the OAuth install.

Run the tests with `./gradlew test`, or the whole build with `./gradlew build`.
For IntelliJ IDEA, see [docs/setup-intellij-idea.md](./docs/setup-intellij-idea.md).

A `.env` can hold real Shopify credentials and a remote monolith's URL.
What that means for running the service and for automation is under "Operational boundary" in `CLAUDE.md`.


### Building a container

```sh
docker build -t dropnext-shopify-service:local .
docker run --rm --env-file .env -p 9999:9999 dropnext-shopify-service:local
```

The image listens on `9999` (`ENV PORT=9999`).
Deploying goes through `dnc` (`dnc -e staging deploy` from this checkout); see `../dropnext-infra/DEPLOY.md`.


### Codegen

#### Graphql (Shopify Admin API)

The service speaks Admin API **`2026-04`**.
Bumping the version touches several places that must agree; the procedure is in
[`.claude/rules/graphql.md`](.claude/rules/graphql.md).
The schema is committed at `src/graphql-schema/schema.graphql`, and the JetBrains
[Graphql plugin](https://plugins.jetbrains.com/plugin/8097-graphql) reads it from there:
its own introspection does not work well against Shopify.

#### OpenAPI (the monolith contract)

The bodies of every call between the DSS and the monolith are generated from
[`src/resources/monolith-dss-openapi.json`](src/resources/monolith-dss-openapi.json), a copy of the document the
monolith serves at `/openapi.json`.
Never hand-write a DTO from it, and never hand-edit the copy: refresh it from a local monolith instead,

```sh
curl -sS -H "Authorization: Bearer $DSS_TO_MONOLITH_API_KEY" "http://127.0.0.1:8080/api/shopify-service/v1/openapi.json" > src/resources/monolith-dss-openapi.json
```

in the same work session as the monolith change (see `../CLAUDE.md`, "Cross-repo couplings").

`./gradlew checkMonolithContractCopy`, part of `build`, compares the copy with the document the sibling
`../dropnext-monolith` checkout last rendered (`./gradlew renderDssOpenApi` there).
It prints every difference and fails only on a breaking one.
Without the sibling, or before it has rendered the document, it skips with a reason.


### Shopify Partner app

There are two apps, and both stay.
Staging's is custom-distributed (`SHOPIFY_APP_CUSTOM=true`): it is not in the App Store, its settings are kept by hand
as this section lists them, and the consequences are listed under "Shopify app distribution" in
`.claude/rules/oauth-install.md`.
Production's is a public app, a new one with its own client credentials, described by `shopify.app.toml`. Shopify
installs it itself (managed installation), and the embedded page gets its token by Shopify's token exchange: it has no
OAuth callback (see `.claude/rules/oauth-install.md`).

* The custom app's **Allowed redirection URL** is exactly `{DSS_BASE_URL}{OAUTH_REDIRECT_PATH}`
  (the path defaults to `/oauth/callback`).
* The scopes the install requests are code, never a setting: `ShopifyAccessScope` in
  `src/dropnext/dss/domain/ShopifyAccessScope.kt`.
  Changing them takes a deploy of this service, and for each app a release of its own:
  * the public app: the same list in `shopify.app.toml` (a test keeps the two equal), released with
    `shopify app deploy`. Shopify asks a merchant who has the app to approve the added scopes the next time they open
    it, and the embedded page then exchanges a token with them;
  * the custom app: the Partner Dashboard, and an installed shop keeps what it granted until it opens the install link
    again.

  The list ([access scopes](https://shopify.dev/docs/api/usage/access-scopes)):
  * `read_products`: loading a product for the product webhooks, and the product count on the install page.
  * `read_orders`: loading an order for the order webhook, the shipment sync and the tracking updates.
  * `write_merchant_managed_fulfillment_orders`: fulfilling order lines at the merchant's own locations.
  * `write_third_party_fulfillment_orders`: fulfilling order lines at locations a fulfillment service app manages.
  * `write_fulfillments`: adding tracking events to a fulfillment, and canceling one.
* The install subscribes `{DSS_BASE_URL}/webhooks/shopify` to `products/create`, `products/update`,
  `products/delete`, `orders/create` and `app/uninstalled`, and removes any other subscription at that address.
* Shopify's compliance topics (`customers/data_request`, `customers/redact`, `shop/redact`) cannot be subscribed
  through the Admin API: an app that declares them in its configuration has them delivered to the same address, and
  the service forwards each to the monolith (`POST /stores/privacy-requests`).
* The custom app's settings are kept by hand in the dashboard, and are not described in a
  `shopify.app.toml` released with the Shopify CLI.
  A handful of settings that change about once a year does not pay for what the file brings along:
  the CLI (a Node tool) in a Kotlin repo, `shopify app deploy` as a second release next to `dnc deploy`,
  and fields of its own to keep right (`application_url`, `embedded`).
  The public app, being a new one, starts with one.


### Environment variables

`Config.from(env)` in `src/dropnext/dss/boot/config/Config.kt` is the one place that reads them.
A value it cannot use fails the boot with a message naming the variable.

| Variable | Required | Description |
| -------- | -------- | ----------- |
| `SHOPIFY_APP_CLIENT_ID` | yes | The app's client id, for the OAuth install, the token exchange, the ID token's audience, the token refresh and the link into the app in the admin (`/admin-app`). The monolith does not have it. |
| `SHOPIFY_APP_CLIENT_SECRET` | yes | The app's secret: the OAuth HMAC, the code and token exchanges, the ID token's signature, the token refresh the monolith asks for, and the webhook HMAC. Only this service holds it. |
| `DSS_BASE_URL` | yes | This service's public `https://` origin (a tunnel in development). |
| `SHOPIFY_APP_CUSTOM` | no | `true` for the custom app (staging): the monolith's install link, the OAuth callback, the install page and `PUT /stores/api-key`. Absent or `false` is the public app: Shopify installs it from its App Store listing, `/app` is the embedded page, which gets the shop's token by a token exchange (`POST /app/install`), hands the monolith a pending installation and links an unclaimed install to the retailer portal, and `/admin-app` is the monolith's link into it. `/install` and the OAuth callback answer it a `404`. |
| `SHOPIFY_SHOP_LINK_KEY` | public app | Signs the shop link with which the public app's embedded page sends an unclaimed install to the retailer portal. The same value as the monolith's, never Shopify's client secret. At least 32 characters; required unless `SHOPIFY_APP_CUSTOM=true`. |
| `OAUTH_REDIRECT_PATH` | no | Default `/oauth/callback`. Must match the custom app's redirection URL. |
| `PORT` | no | `8080` when unset; an empty value means the image's `9999`. Anything that is not a port fails the boot. |
| `MONOLITH_BASE_URL` | yes | The root URL of the monolith's DSS API, such as `https://staging.dropnext.com/api/shopify-service/v1`, without a trailing slash. Its origin is also where the install page sends the merchant on (`/retailer-portal`), so it must be the host the portals are on. |
| `MONOLITH_API_PREFIX` | no | A further path inserted after the base URL. Empty by default. |
| `DSS_TO_MONOLITH_API_KEY` | yes | The bearer token sent on every monolith call. A value the monolith answers `401` for makes the task exit before it takes traffic. |
| `MONOLITH_TO_DSS_API_KEY` | yes | The bearer token every monolith call to the DSS must carry. At least 32 characters. |
| `DSS_ALLOW_INSECURE_MONOLITH` | no | `true` lets `MONOLITH_BASE_URL` be `http://`. Only together with `DSS_MODE=DEV`. |
| `DSS_MODE` | no | `PROD` (default) or `DEV`. `DEV` logs one line per request (method, path, status). |
| `LOGFLARE_SOURCE_NAME` | no | The Logflare source to ship logs to, e.g. `dropnext.dss`. Shipping needs this and `LOGFLARE_API_KEY`. |
| `LOGFLARE_API_KEY` | no | The Logflare account key. In AWS it comes from the secret, through `DROPNEXT_SECRETS_JSON`. |
| `LOGFLARE_ENDPOINT` | no | Default `https://api.logflare.app`. |
| `VERSION_TAG` | no | The version `/health` and the logs report. The Dockerfile bakes in the image tag `dnc` passes; a local run reads `local-dev`. |
| `DROPNEXT_SECRETS_JSON` | no | A JSON object of variable names to string values, read as if each entry were a variable of its own. Every other source wins over an entry. Not set locally. |

Secrets never go into a repository: in AWS they live in Secrets Manager (`dropnext/<env>/dss`, `dnc edit-secrets`).
ECS injects the whole secret as the one variable `DROPNEXT_SECRETS_JSON`, and the service expands it.
So a new secret key needs no infra change: add it to the secret and read it in `Config.from`.
The startup log names the keys it read from the JSON, and warns about any that another source overrides.
Locally nothing changes: the process environment and `.env` hold the values.


### Troubleshooting

* **The service exits at startup.** The error it prints names the variable it could not use.
* **Shopify refuses the OAuth callback.** `{DSS_BASE_URL}{OAUTH_REDIRECT_PATH}` must match the app's redirection URL
  exactly.
* **A monolith call to the DSS gets a `401`.** A bare `401` with `WWW-Authenticate: Bearer` means the bearer token was
  missing or wrong. A `401` with a JSON body means the DSS has no Shopify Admin token for the shop: complete the
  install, or `PUT /stores/api-key`.
* **The install page says the token was not saved, and the log shows a `404` with an HTML body.** `MONOLITH_BASE_URL`
  points at a host or path where the monolith's DSS API is not mounted.
* **The monolith URL is refused as insecure.** Use `DSS_ALLOW_INSECURE_MONOLITH=true` with `DSS_MODE=DEV`, and only on a
  developer machine.
