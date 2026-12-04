package dropnext.dss.handler

import dropnext.dss.domain.MonolithPersistOutcome
import dropnext.dss.lib.ktor.DssError
import dropnext.dss.lib.shopify.graphql.ShopifyError
import dropnext.dss.lib.shopify.graphql.throttledRetryAfter
import dropnext.dss.lib.shopify.oauth.OAuthError
import dropnext.dss.workflow.CATALOG_BUDGET_FLOOR


/**
 * Maps a Shopify failure onto the HTTP answer: what Shopify refused is the caller's problem, a
 * refused token is ours to fix by reinstalling, a grant that lacks a scope by re-authorizing, what failed on the way is
 * upstream.
 *
 * An upstream failure is a `502` whether or not a retry can fix it ([ShopifyError.isRetryable]). The monolith retries a
 * `5xx` into its dead-letter queue, where the message waits to be replayed once the cause is fixed, and drops a `4xx` for
 * good; a query Shopify will not run is not the caller's fault, so it gets the answer that keeps it. So does a scope the
 * install does not ask for, which only a deploy adds. A missing scope the install asks for is a `403` instead: retrying
 * cannot fix it before the merchant acts. Once the store is re-authorized, the monolith re-enqueues the shipment syncs
 * and replays the newest tracking checkpoint per shipment.
 *
 * The one exception is throttling, a `429` that says how long to wait: the monolith retries it as well, and waiting the
 * shop's own refill time is what keeps a retry from being throttled again.
 */
fun ShopifyError.toDssError(): DssError = when (this) {
  is ShopifyError.NotFound -> DssError.NotFound(message)
  is ShopifyError.UserError -> DssError.InvalidRequest(message)
  is ShopifyError.TokenRejected -> DssError.ShopifyAdminTokenRejected(httpStatus)
  is ShopifyError.AccessDenied ->
    if (needsDeploy) DssError.UpstreamFailure(message) else DssError.ShopifyAccessScopeMissing(requiredScopeHandles)
  is ShopifyError.GraphqlError, is ShopifyError.HttpError ->
    throttledRetryAfter(CATALOG_BUDGET_FLOOR)?.let { DssError.Throttled(it) } ?: DssError.UpstreamFailure(message)
  is ShopifyError.Network -> DssError.UpstreamFailure(message)
  // The decoder's complaint quotes Shopify's body, which can carry customer data: the log has it, the caller gets the gist.
  is ShopifyError.Undecodable -> DssError.UpstreamFailure("Shopify's answer could not be read")
  // Nothing upstream failed and nothing in the request is wrong: this service cannot load the whole shop's data yet.
  is ShopifyError.Truncated -> DssError.Unsupported
  // A `5xx`, so the monolith retries it: a later attempt may find the shop's rate budget less drained.
  is ShopifyError.TimedOut -> DssError.UpstreamFailure(message)
}

/**
 * A merchant's browser reads these. A code Shopify refused is theirs to redo, so the answer says to start the
 * install again; Shopify not answering is upstream, and the page stays as terse as before.
 * The two refusals of a refresh never come out of a code exchange; they are answered as the refresh route answers them.
 * Nor does a refused ID token, which the embedded page's install answers as an unverified request.
 */
fun OAuthError.toDssError(): DssError = when (this) {
  is OAuthError.CodeRejected ->
    DssError.InvalidRequest("OAuth failed: Shopify refused the authorization code (HTTP $httpStatus); start the install again")
  is OAuthError.Transport -> DssError.UpstreamFailure("OAuth failed: could not exchange authorization code")
  is OAuthError.RefreshTokenRefused, is OAuthError.RefreshRejected -> toTokenRefreshDssError()
  // The embedded page's token exchange: a fresh load of the app from the Shopify admin brings a fresh ID token.
  is OAuthError.IdTokenRejected -> DssError.UnverifiedEmbeddedRequest("Open the app from your Shopify admin again.")
}

/**
 * The monolith's token refresh: only Shopify's final refusal of the refresh token is told apart (a `401` with its own
 * code), as only that clears the store's tokens. Everything else is a `502` the monolith may retry, a refusal of the
 * app's own credentials included.
 */
fun OAuthError.toTokenRefreshDssError(): DssError = when (this) {
  is OAuthError.RefreshTokenRefused -> DssError.ShopifyRefreshTokenRefused
  else -> TOKEN_NOT_REFRESHED
}

private val TOKEN_NOT_REFRESHED = DssError.UpstreamFailure("Shopify did not refresh the token")

/**
 * A token the monolith did not persist is cached here regardless, so the answer has to say that the
 * monolith does not have it. A store the monolith says it does not know is the caller's to fix; anything else,
 * a router's `404` included, is the monolith's, and a retry of the same request is safe.
 * The monolith's own message stays in the log.
 */
fun MonolithPersistOutcome.Failed.toDssError(): DssError = when {
  storeNotFound -> DssError.NotFound("the monolith knows no store for this shop; the token is cached in memory only")
  httpStatus == null -> DssError.UpstreamFailure("the monolith did not answer; the token is cached in memory only")
  else -> DssError.UpstreamFailure("the monolith answered HTTP $httpStatus; the token is cached in memory only")
}

