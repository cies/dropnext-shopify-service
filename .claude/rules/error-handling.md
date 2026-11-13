---
paths:
  - "src/**/*.kt"
---
# Rules for error handling

Referenced from `CLAUDE.md` ("Error handling"), which has the short version.

- **Expected failures are values, not exceptions.** Every outbound call returns a result4k `Result`:
  `ShopifyResult<T>` with a `ShopifyError` (`Network`, `TokenRejected`, `AccessDenied`, `HttpError`, `GraphqlError`,
  `UserError`, `NotFound`, `Undecodable`, `Truncated`, `TimedOut`), each of which knows whether a retry can help
  (`isRetryable`) and whether only a human can make it help (`needsHumanAction`), or `MonolithResult<T>` with
  a `MonolithError` (`Transport`, `Rejected`, `Undecodable`). `AccessDenied` is a response whose top-level errors are
  all `ACCESS_DENIED`, with the scope handles Shopify's messages name: the one retryable failure that waits for the
  merchant to re-authorize the app, unless every handle is one the install does not ask for (`needsDeploy`), which no
  re-authorization grants and so is not retryable. The triage — transport exception, top-level
  Graphql errors, a payload's `userErrors`, a non-success status — happens once, inside `HttpShopifyGraphqlService`
  and `HttpMonolithService`; a caller pattern-matches on `Success` / `Failure` and never sees the wire. Workflows pass
  the same result up. Exceptions are for bugs.
- **Handlers answer through `DssError`** (`lib/ktor/DssError.kt`): a handler names the failure shape
  (`InvalidRequest`, `MissingShopifyAdminToken`, `UpstreamFailure`, …) and `respondError` / `respondTextError` pick
  the status and body — no scattered `call.respond(HttpStatusCode.BadRequest, …)`. `ShopifyError.toDssError()` in
  `handler/` is the one mapping from a failure to an answer. An escaped exception becomes `DssError.Internal`.
- **Request-shape failures are the framework's.** A body Ktor cannot decode is a `BadRequestException`, a body the
  domain validators reject (`installRequestValidation` runs them through Ktor's `RequestValidation` plugin) is a
  `RequestValidationException`; `installStatusPages` maps both to the `400` of `DssError.InvalidRequest`, so a handler
  calls `call.receive<T>()` and only ever sees a valid request. The values-not-exceptions rule is for domain and
  upstream failures, which happen after that point.
- **Generic error messages in production**: never leak internal state or an upstream response body to the caller;
  the details go to the log, under the request's `trace_id`.
