---
paths:
  - "src/dropnext/dss/handler/**/*.kt"
  - "src/dropnext/dss/routing/**/*.kt"
  - "src/dropnext/dss/mapper/**/*.kt"
  - "src/dropnext/dss/lib/monolith/**"
  - "src/dropnext/dss/lib/ktor/**"
  - "src/resources/monolith-dss-openapi.json"
  - "test/dropnext/dss/handler/**"
---
# Rules for the monolith-facing API and the monolith client

Referenced from `CLAUDE.md` ("Where the subsystems are described").

## Monolith-facing endpoints (DSS internal REST)
Mounted by `monolithWebhookRoutes` inside `authenticate(MONOLITH_WEBHOOK_AUTH)`: every request carries
`Authorization: Bearer <MONOLITH_TO_DSS_API_KEY>`, compared in constant time by the `bearer` provider that
`lib/ktor/installMonolithWebhookAuth.kt` installs, so the handlers never check auth themselves. A missing or wrong
token is the RFC 6750 challenge: a bare `401` with `WWW-Authenticate: Bearer realm=dss-internal`. A body that does not
decode or does not pass the domain validators is a `400` shaped by `StatusPages` before the handler's `receive` returns
(see `.claude/rules/error-handling.md`).

| Route | Body | Does |
|---|---|---|
| `POST /sync-shipments-with-fulfillments` | `SyncShipmentsWithFulfillmentsRequest` | `syncShopifyShipmentsToFulfillments`: reconciles the order's fulfillments with every live shipment the monolith sends: cancels the fulfillments under the retired tracking numbers that no live shipment's content matches, creates one for each live shipment that has none and fits whole, skips what does not fit, and answers a per-shipment report (calculate → determine → effect, within `SHIPMENT_SYNC_BUDGET`, 25 s under the 30 s the monolith waits; see `docs/FULFILLMENT_VERIFICATION.md`). |
| `POST /tracking-update` | `TrackingUpdateRequest` | `syncShopifyTrackingEvent`: a tracking status becomes a Shopify `FulfillmentEvent`, unless the fulfillment's newest 50 events (`fulfillmentEvents`) already hold one with the same status at the same second: then that event's id is answered and nothing is created, because the monolith delivers an update at least once. A failed read of the events fails the call, so the monolith retries it. |
| `GET /products/catalog?shop=` | — | `readShopifyCatalog`: every variant the shop has, grouped under its product (`ShopCatalogResponse`), plus `next_request_after_seconds`, the wait the shop's rate budget calls for before the monolith's next call. Walks `productVariants` to the end inside the DSS, waiting for the bucket to refill when it drops under half and asking again for a page that failed retryably; answers the whole catalog or fails, never a partial one, because the monolith soft-deletes whatever the answer omits. A throttled page waits for the refill Shopify reports; a cursor that does not advance fails the walk; the whole walk is bounded by `CATALOG_READ_BUDGET` (140 s, under the monolith's 150) and answers `502` past it, so it never outlives the caller. |
| `POST /products/fetch` | `FetchProductsRequest` | `fetchShopifyProducts`: the named products (at most `MAX_PRODUCTS_PER_FETCH`) as the `ProductVariantItem`s a `products/update` webhook would upsert, the ids Shopify no longer has, the ids it did not get to (`unfetched_shopify_product_refs`) and `next_request_after_seconds`. Loads one product at a time, every page of its variants (`loadShopifyProduct`), paced like the catalog walk (`ShopifyReadPacer`). A product is answered whole or listed as not fetched: at the first product that keeps failing, or at `FETCH_PRODUCTS_BUDGET` (25 s, under the 30 s the monolith waits), the fetch answers what it loaded and lists the rest. Only a fetch that loaded no product fails (a `429` when throttled, a `502` past the budget). Reads only; the monolith stores the answer. |
| `PUT /stores/api-key` | `UpdateStoreApiKeyRequest` | Caches the shop's Admin token in memory and forwards it to the monolith, with `granted_access_scopes` and `missing_access_scopes` as they came (the monolith sends neither); answers `502` (or `404` for a store the monolith does not know) when the monolith did not persist it, with the token still cached. A blank `api_key` or a non-positive `shopify_shop_ref` is a `400` before the cache is touched; `shopify_shop_ref` is `null` when unknown. An expiring token comes with `refresh_token`, `expires_in` and `refresh_token_expires_in`, all three or none (a `400` otherwise): the token is cached until shortly before its expiry, and the three are forwarded, never kept. The body is the one the monolith's own `PUT /stores/api-key` takes, which is where the generated DTO comes from: the monolith's document describes the calls it makes, and this route is not one of them, so this table is its description. |
| `GET /stores/shopify-status?shopify_subdomain=` | — | `ShopifyStoreHandlers.handleShopifyStoreStatus` (`ShopifyStoreStatusResponse`): see below. |
| `POST /stores/shopify-webhooks/register` | `RegisterShopifyWebhooksRequest` | `ShopifyStoreHandlers.handleRegisterShopifyWebhooks` (`RegisterShopifyWebhooksResponse`): see below. |
| `POST /stores/shopify-token/refresh` | `ShopifyTokenRefreshRequest` | `ShopifyStoreHandlers.handleShopifyTokenRefresh`: trades the monolith's refresh token for the shop's next pair at Shopify's token endpoint (`ShopifyOAuthService.refreshAccessToken`, form-encoded, with the app's client id and secret, which only this service holds) and answers it (`ShopifyTokenRefreshResponse`, Shopify's lifetimes in seconds). Shopify's `401` `invalid_request`, its final refusal of the refresh token, is a `401` `ShopifyConnectionError` with `code` `shopify_refresh_token_refused`, the one answer on which the monolith clears the store's tokens; any other failure is a `502` (a refusal of the app's credentials logged at `error`). A malformed subdomain or a blank token is a `400` before Shopify is called. Neither token is cached or logged. The monolith calls it holding the store's row lock, from its job or from inside the `GET /stores` this service is waiting for. |

A shop Shopify throttled is answered `429` on every monolith-facing route, with the contract's `ThrottledError` body
(`retry_after_seconds`: the time the shop's point bucket needs to refill to half and to hold the refused query's
requested cost, from what Shopify reported, or ten seconds when it reported nothing; `throttledRetryAfter`) and the
same number in `Retry-After`, so the monolith waits the shop's real refill rather than a backoff of its own.

On these routes the two refusals that need the merchant are told apart by status: `401` is a shop without a token or
with one Shopify rejects (reinstall the app), `403` is a grant that lacks an access scope the operation needs
(`DssError.ShopifyAccessScopeMissing`, from `ShopifyError.AccessDenied`; re-authorize the app). Their body is the
contract's `ShopifyConnectionError`, the `ApiError` fields plus what the monolith reads without parsing the message:
`code` (`shopify_token_missing`, `shopify_token_rejected` or `shopify_access_scope_missing`, from
`DssError.shopifyConnectionCode()`) and, for the `403`, `required_access_scopes`, the handles Shopify named. A stopped
shipments sync carries the same `code` in its own body. `403` is otherwise only `InvalidSignature`, which no
monolith-facing route answers. The monolith reads both as refused and stops retrying; the token is kept for a `403`. A scope the install
does not ask for (`ShopifyError.AccessDenied.needsDeploy`: every handle Shopify named is outside `ShopifyAccessScope`)
is no `403`: no re-authorization grants it, so it is a `502`, as any query Shopify will not run, until a deploy adds it.

The store status and the webhook registration are mounted by `shopifyStoreRoutes`, inside the same
`authenticate(MONOLITH_WEBHOOK_AUTH)` block, and answer the contract's DTOs, whose rows `mapper/toShopifyStoreStatusRows.kt`
builds from the domain's reports. `GET /stores/shopify-status?shopify_subdomain=` answers whether the shop's token resolves, which scopes of `ShopifyAccessScope` its grant lacks
(`access_scopes`: `complete`, `missing`, or `unknown` when Shopify cannot list them, which fails nothing else) and, from
a read-only `scanShopifyWebhooks`, one row
per handled webhook topic (`active` at our callback URL with the payload fields the topic declares, no filter and JSON,
`mismatched` when subscribed there otherwise, or `missing`, plus stale subscriptions pointing elsewhere) and the
`obsolete` subscriptions at our URL for a topic the service does not handle, so "is this shop still subscribed" can be
asked without a reinstall; an access scopes query that finds the token refused is reported to the monolith (see `.claude/rules/webhooks.md`, "Shopify
access problems") and answered `401` at once, without the scan. `POST /stores/shopify-webhooks/register` (`shopify_subdomain` in the body, a blank one a `400` from
`validateRegisterShopifyWebhooksRequest`) runs the install's registration for one shop without the
merchant (`reregisterShopifyWebhooks`): it is how a change to the handled topics or their payload fields reaches a shop
installed before it, and the monolith calls it once per shop it wants to bring along. It answers the same rows with
what the run changed (`added`, `updated`, `repointed`, `not_applied`, `failed`, obsolete ones `deleted` or
`delete_failed`) and a `summary` of the counts; a failed scan is a `502`, because a run without it would register blind
and delete nothing, a `403` on both routes when the grant does not reach the subscriptions, or a `401` when Shopify
rejects the token. It never touches the token.

The other inbound routes are the custom app's OAuth pair (`/install`, `/oauth/callback`), the public app's embedded
page (`/app`, `POST /app/install`, `/admin-app`; see `.claude/rules/oauth-install.md`) and the diagnostics endpoints (`/`,
`/health`, `/api`, `/api/redirect-url`); all of them are constants in `path/Paths.kt`. `/health` answers
`503` with `status=warming_up` until the warm-up is done (see `.claude/rules/runtime.md`) and `200` with `status=ok`
after; it is the one route the readiness gate touches.

The canonical contract is the monolith's `/openapi.json`, checked in here as `src/resources/monolith-dss-openapi.json`;
the DTOs (`dropnext.dss.contract`) and `OutBoundMonolithPaths` are generated from it — never
hand-write either (`ArchitectureTest` checks). Refreshing the copy is a manual step done in the same work session as
the monolith change (see `../CLAUDE.md`, "Cross-repo couplings").

## Outbound monolith integration
`HttpMonolithService` is the single HTTP boundary to the monolith; `MonolithService` is its interface and
`FakeMonolithService` (in `test/`) the recording fake.

- Base URL: `MONOLITH_BASE_URL` (+ optional `MONOLITH_API_PREFIX`); the paths come from the generated `OutBoundMonolithPaths`.
- Auth: `DSS_TO_MONOLITH_API_KEY` (required, as the monolith requires it), sent as a Bearer token on every call.
- Timeouts and retries (`lib/ktor/httpClientBuilders.kt`, where each number is explained): a monolith call may take
  5 s and is retried up to 3 times on a dropped or refused connection or a `5xx` (never on a timeout), after 0.5, 1, and
  2 s, except when made for a webhook, whose four-second budget fits one retry (`WEBHOOK_MONOLITH_MAX_RETRIES`); a
  Shopify call may take 10 s and is never retried, so a non-idempotent mutation is never sent twice. Both fit
  inside the 30 s the monolith waits for the routes it calls. Every repeated attempt logs its failure
  (`Monolith call failed, retrying …`) before the backoff: when a webhook's budget cuts the retries short, that line is
  the only record of what the monolith answered.
- `DSS_ALLOW_INSECURE_MONOLITH=true` is **dev-only** — it needs `DSS_MODE=DEV` (`PROD`, the default, refuses the flag
  at startup), and production rejects a non-HTTPS monolith URL at startup.
- Every method returns a `MonolithResult<T>` whose `MonolithError` is `Transport` (no answer), `Rejected`
  (status plus the parsed `MonolithErrorBody`, including the monolith's `trace_id`) or `Undecodable` (a success whose
  body is not the contract's DTO). Log it through
  `logMonolithFailure` (transport and 5xx → error, otherwise warn) so the two services' logs can be correlated.
- Every request carries our `trace_id` as `X-Trace-Id`, so the monolith's log lines for a call can be found from ours.
- `postStoreUninstall` (`POST /stores/uninstalls`) forwards an `app/uninstalled`: the shop's subdomain, Shopify's
  shop ref from the payload (null without one), the delivery's `X-Shopify-Triggered-At` as `uninstalled_at` and its
  `X-Shopify-Webhook-Id` as `shopify_webhook_ref`, once Shopify confirmed the uninstall (see `.claude/rules/webhooks.md`).
  Any `200` is done, `disconnected` true or not (a redelivery, a stale uninstall, a shop the monolith does not know).
  A failure is answered `502`, so Shopify redelivers, when a redelivery can help: a `5xx`, a transport failure or a
  refused key (`401`/`403`). Any other refusal (a `409`, a `400`) is answered `200` with `error=`, as for every topic.
- `postStorePrivacyRequest` (`POST /stores/privacy-requests`) forwards a compliance webhook: the topic, the signed
  body's shop domain and `shop_id`, the delivery's `X-Shopify-Webhook-Id`, the orders it names and a data request's id.
  The monolith answers `200` once it recorded the request (a redelivery with the first recording's ids). Unlike every
  other forward, any failure is answered `502`, a `400` included: a privacy request is never acknowledged unrecorded.

- `putPendingInstallation` (`PUT /pending-installations`) hands over the public app's install from the embedded page's
  token exchange (`POST /app/install`); anything but a `200` fails the install, which the page then says. `getPendingInstallation`
  (`GET /pending-installations?shopify_subdomain=`) is the embedded page's question; only the monolith's own `404` is
  "none", a router's is no answer.

## API-related DTO conventions
- **snake_case JSON keys**: All API-exposed DTOs (request and response bodies) use `snake_case` for their JSON field
  names. Kotlin properties remain `camelCase` — the mapping is done with `@SerialName("snake_case_name")` annotations
  on each multi-word property. Single-word properties (e.g. `status`, `quantity`) do not need `@SerialName`.
  `ArchitectureTest` fails a `@Serializable` class in `src/` whose multi-word property has no `@SerialName`, or whose
  `@SerialName` is not snake_case.
- **Separate blank lines between properties**: In API DTOs with `@SerialName` annotations, add a blank line between
  each property for readability.
- **DTOs on the DSS ↔ monolith contract are generated** into `dropnext.dss.contract`: change
  `src/resources/monolith-dss-openapi.json` (and the monolith that serves it), never hand-write a DTO or reuse a
  generated one as an internal model or vice-versa.
