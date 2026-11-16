---
paths:
  - "src/**/*.kt"
  - "src/resources/logback.xml"
---
# Rules for logging

Referenced from `CLAUDE.md` ("Where the subsystems are described"). Shared with the monolith.

Every line goes to the console appender in `logback.xml`. Two things are switchable on top of it, and both are off
unless configured, which is how the monolith does it too.

- **Logflare shipping** (`LOGFLARE_SOURCE_NAME` + `LOGFLARE_API_KEY`, optional `LOGFLARE_ENDPOINT`). `attachLogflareAppender`
  in `app.kt` adds the appender after the environment is read — `logback.xml` is parsed long before the service knows
  its configuration, so it cannot carry these values. The appender ships the MDC with every event, so the request's
  `trace_id` arrives as a queryable field and a webhook can be followed across DSS and the monolith. The shipping half
  (`LogflareBatchSender`) holds a bounded queue and its own JDK HTTP client: a log shipper must never park the thread
  that logged, and must not depend on the clients being closed at shutdown. It is stopped last in the shutdown hook,
  which drains what is queued.
- **Per-request call logging** (`DSS_MODE=DEV`). Off in `PROD`, the default, as in the monolith, whose request and
  query logs exist in its `DEV` mode only; this is the same bargain under the same name. The plugin itself
  (`installCallLogging`) is always installed, because its `callIdMdc` is what puts the trace id in the MDC and wraps
  the request in `MDCContext`; the mode only mutes the line. The format is spelled out rather than left to Ktor's
  default, which logs the whole URI — see "Security" in `CLAUDE.md`.
- **The trace id** comes from Ktor's `CallId` plugin (`installCallId`): the caller's `X-Request-Id` or `X-Trace-Id`
  when present and acceptable (at most 64 characters of ASCII letters, digits and `-_.:/`; anything else is replaced,
  never refused), 16 hex characters otherwise, echoed as `X-Trace-Id` on every response. The monolith client carries
  the client-side `CallId` plugin, which forwards it as `X-Trace-Id` from the coroutine context; nothing reads the
  MDC to do so.
- **The rest of a request's context** travels the same way, under the MDC keys of `lib/slf4j/mdc.kt`. Of these only
  `trace_id` is a value the monolith logs too, which is what makes one Logflare query return both services' lines;
  `route` and `method` are spelled as the monolith's keys of the same name, and the rest are this service's own.
  `route` (the path, never the query string) and `method` are on every line of a call; `topic` and
  `shopify_webhook_ref` (spelled as the monolith's contract key for it; the `X-Shopify-Topic` and `X-Shopify-Webhook-Id`
  headers as sent, cut to the trace id's 64 characters, since they are unverified until the HMAC is) on every line of a
  webhook delivery, the HMAC rejection's included. All four are `CallLogging` providers in `installCallLogging`.
  `shop` (the normalized host) is set where each handler resolves the shop, through `withMdcEntries`, the one way to add
  a value to the MDC (`ArchitectureTest` keeps `org.slf4j.MDC` and `MDCContext` inside `lib/slf4j`). The bar for that
  is where the shop is trusted: on the webhook route after the HMAC check (which signs the body, not the
  `X-Shopify-Shop-Domain` header, so the value is as trusted as the transport), on every other route as soon as
  `ShopDomain.parse` accepts the value, which on the OAuth callback is before its HMAC and state checks (nothing logs in
  between). A line logged before that point, such as the HMAC rejection or `StatusPages`' line for an exception thrown
  inside the block, carries no `shop`. The Logflare appender adds `service=dss` and `version` (the `VERSION_TAG`) to
  every event it ships, the startup and shutdown lines included. The console pattern prints every MDC entry, but not
  these two.

Quieting a noisy library belongs in `logback.xml` next to the two that are already there.

## Logging conventions
Mostly shared with the monolith, so a line from either service reads much the same way in Logflare.

- **One logger per file**: `private val log = KotlinLogging.logger {}`, lambda-style calls (`log.info { … }`,
  `log.warn(e) { … }`), never a `LoggerFactory.getLogger` outside the Logflare wiring in `app.kt`.
- **`domain` does not log**: a domain function returns its answer, it does not narrate it (`ArchitectureTest` forbids
  the import). Neither does `boot/config`: it is read before the Logflare appender is attached, so it fails the boot
  instead. Nor do the mappers: they answer what the caller logs (`MonolithOrderMapping`, `MonolithProductMapping`).
  Workflows and handlers log; `lib` logs only its own failures.
- **Messages are prose with `key=value` detail**, e.g. `Webhook verified topic=orders/create bodyBytes=812`; a value
  the MDC already carries (the trace id, the shop, the route, the webhook ref) is never interpolated.
- **Detail keys are camelCase, MDC keys snake_case**: a key in a message is `productRef=`, `tookMs=`,
  `requiredScopes=`, and one that holds a Shopify gid says so (`orderGid=`, `subscriptionGid=`), never a bare `id=`.
  An MDC key is a Logflare field, spelled as the monolith spells its fields: `trace_id`, `shopify_webhook_ref`.
  Values stay as they are (`reason=budget_exhausted`, `error=monolith_409`). A line logged where the MDC has
  no `shop`, such as the warm-up's, names the shop in its message.
- **Levels**: `error` for what needs a human (a bug, an upstream down), `warn` for a refused request or a failed
  optional step, `info` for one line per meaningful event, never per loop iteration. The root level is `INFO`
  everywhere; there is no `LOG_LEVEL` variable.
- **Nothing secret, nothing bulky**: no tokens, no `Authorization` headers, no request or response bodies, no query
  strings. Secrets are value classes that print `***`, so interpolating one by accident prints nothing useful.
- **Console pattern** `%d{HH:mm:ss.SSS} [%-5level] %logger{36} - %msg | %X%n`, the same as the monolith's: the
  message, then every MDC entry that is set (`%X` without a key prints `key=value` pairs, comma-separated and in no
  fixed order, so one pattern fits both services' keys and a new key needs no edit), no thread name (under coroutines
  it names a pool worker).
