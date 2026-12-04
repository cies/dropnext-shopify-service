---
paths:
  - "src/dropnext/dss/*.kt"
  - "src/dropnext/dss/boot/**"
  - "test/dropnext/dss/*.kt"
  - "test/dropnext/dss/boot/**"
  - "test/dropnext/dss/testutil/helper/DssApp.kt"
---
# Rules for the dependency wiring, the warm-up and readiness

Referenced from `CLAUDE.md` ("Where the subsystems are described").

## Dependency wiring
There is no request context and no service locator; everything reaches a handler through its constructor.

- `dssDependencies(config, …)` in `dependencies.kt` builds the entire graph once. Every parameter has a production
  default, and the defaults are evaluated lazily in declaration order, so overriding an early one flows into the later
  ones: pass `httpClient = shopifyRewritingHttpClient(port)` and the `ShopifyGraphqlServiceFactory` and
  `ShopifyOAuthService` defaults pick it up.
- `Application.dssModule(deps)` in `dssModule.kt` is the one composition root: plugins, then every route family.
  `main` installs it into the CIO server and a request → response test installs it under `testApplication`, so the
  stack under test is the production stack (same auth guard, same error shaping, same trace ids).
- Lifecycle belongs to Ktor. `main` registers no shutdown hook of its own: `embeddedServer` does that, with the grace
  period set in its `configure` block, and the module subscribes `deps.close()` to `ApplicationStopped`, so the HTTP
  clients close both on SIGTERM and at the end of every `testApplication`. `DssDependencies` is `AutoCloseable`.
- Tests build the same graph with fakes substituted (`monolithService = FakeMonolithService()`, an
  `InMemoryShopTokenStore` with a known token) and then exercise `deps.shopifyWebhookHandlers` and friends, or the
  whole module, so the routing wired in production runs unchanged.
- The shop token has one owner, the `ShopTokenStore`: handlers ask the factory for a service and call `remember` on
  the store; nothing else reads or writes tokens. An expiring token is remembered with its expiry, and one with less
  than `SHOP_TOKEN_REFRESH_MARGIN` left is a miss: the monolith's `GET /stores` answers a refreshed one. The DSS never
  refreshes a token on its own, and never keeps a refresh token: it trades one at Shopify only when the monolith asks
  (`POST /stores/shopify-token/refresh`), and puts the answer in no cache.
- Every collaborator that talks to the outside world is an interface with one real and one fake implementation:
  `MonolithService` / `HttpMonolithService` / `FakeMonolithService`, `ShopifyGraphqlService` /
  `HttpShopifyGraphqlService` / `FakeShopifyGraphqlService`, `ShopifyGraphqlServiceFactory` /
  `HttpShopifyGraphqlServiceFactory` / `FakeShopifyGraphqlServiceFactory`, `ShopifyOAuthService` /
  `HttpShopifyOAuthService` / `FakeShopifyOAuthService`. Adding an outside dependency means adding all three.
- A `ShopifyGraphqlService` is bound to one shop (its token is injected at construction). Handlers obtain one per
  request through `ShopifyGraphqlServiceFactory.forShop(shop)`, which answers a `ShopLookup`: `Found`, `Missing`
  (answered as `DssError.MissingShopifyAdminToken`, a `401`) or `Unavailable` when the monolith behind the token store
  could not be asked (`DssError.ShopifyAdminTokenUnavailable`, a `502`).
- Workflows are top-level functions that take the services they need as parameters; they never see Ktor server types
  (`ArchitectureTest` checks), so they are testable with the in-memory fakes alone.

## Warm-up and readiness
At a quarter vCPU the first outbound HTTPS call of the JVM costs seconds, more than a webhook's budget, so a fresh task
used to fail its first `orders/create`. `warmUpBeforeTakingTraffic` (`boot/warmup/`) pays that before the task takes
traffic, in two parts that each end in one log line: the **outbound** part (one `getStore` through the webhook monolith
service) needs only the dependency graph and starts on
Ktor's `ApplicationStarted`; the **inbound** part waits for `ServerReady` (the socket is bound) and sends the service
one request over `127.0.0.1` through `HttpWarmUpLoopbackService` (`boot/warmup/`): a self-signed delivery for
`orders/updated` (a topic the service does not subscribe to, so it is acknowledged without work) with webhook id
`warm-up`, so the webhook pipeline's plugins and the HMAC have run once. Both parts name `WARM_UP_PLACEHOLDER_SHOP`, which the monolith answers `404` for. The warm-up changes nothing and never throws for an upstream failure; a step it cannot run is `skipped`
with a reason, a step that goes wrong is `failed` with a countable label.

- **The outbound step is a check**, and its verdict decides whether the task takes traffic
  (`WarmUpReport.verdict`). `checkMonolithAcceptsOurKey` is the `getStore`: any answer, the `404` included, proves the
  monolith accepts `DSS_TO_MONOLITH_API_KEY`. **Only a `401` is fatal**: the step is `rejected`, the outbound line is
  at error, and the verdict is `RefuseTraffic`. A `403`, a `5xx`, a timeout or no answer is a `failed` step and the task
  serves anyway. The inbound step, `warmInboundPipeline` (the delivery), only warms. Nothing checks
  `MONOLITH_TO_DSS_API_KEY` at startup: the DSS cannot see the value the monolith holds.
- **A refused verdict ends the process.** `startWarmUp` then logs `Warm-up refuses traffic: …` at error, leaves
  `Readiness` unmarked and hands the reason to `WarmUp.refuseTraffic`, which production sets to `exitRefusingTraffic`:
  the reason on stderr, then exit status `1` from a thread of its own, so Ktor's shutdown hook (and the Logflare drain)
  is not held up by the coroutine that asked. ECS replaces the task; a rolling deploy keeps the old one serving.
- `Readiness` (`boot/warmup/`) is the flag `/health` reads; `startWarmUp` (same package, called by `dssModule`) marks it in a `finally` when the `WarmUp` returns,
  throws or outlives its budget (`WARM_UP_BUDGET`, 20 s, plus a second's backstop), and when the application stops
  underneath it, unless the `WarmUp` answered `RefuseTraffic`. So a task is ready at the latest ~21 s after start,
  whatever the monolith did, or it exits. Nothing else marks it
  (`ArchitectureTest` checks): a gate opened early sends a still-cold task its first webhook.
- The warm-up runs outside any request, so `startWarmUp` mints its own trace id (`warmup-…`) and hands it to the
  warm-up, which sends it as `X-Trace-Id` on the loopback delivery and puts it in the MDC through `withMdcEntries` (an `MDCContext`, the same element Ktor's
  `callIdMdc` uses), so every line it causes, the clients' retry and failure lines included, carries it.
- `dssModule(deps, warmUp)` takes the warm-up explicitly: `main` passes `deps.warmUp`, the production one over the
  graph's own clients; `withDssApp` passes `WarmUp.NONE` unless a test hands in another, because the production
  warm-up's outbound calls would show up in every fake's recorded calls. The test engine raises `ApplicationStarted`
  but never `ServerReady`, and starts the application on the first request.
