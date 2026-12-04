package dropnext.dss.lib.ktor

import dropnext.dss.contract.ApiError
import dropnext.dss.contract.ShopifyConnectionError
import dropnext.dss.contract.SyncShipmentsWithFulfillmentsFailure
import dropnext.dss.contract.SyncShipmentsWithFulfillmentsResponse
import dropnext.dss.contract.ThrottledError
import dropnext.dss.lib.slf4j.currentTraceId
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import kotlin.math.ceil
import kotlin.time.Duration
import kotlin.time.DurationUnit


/**
 * Outbound error taxonomy for DSS handlers. One sealed hierarchy means handlers describe the
 * failure shape and the central [respondError] / [respondTextError] helpers decide the HTTP
 * status and body — no scattered `respond(BadRequest, …)` calls.
 *
 * JSON endpoints (the OpenAPI DSS contract, served by `MonolithWebhookHandlers`) use [respondError],
 * which emits an [ApiError] (a stopped shipments sync adds its report). The HTML OAuth flow uses
 * [respondTextError] so error pages stay plain text. The request's trace id travels in the
 * `X-Trace-Id` response header on both.
 */
sealed interface DssError {
  val message: String

  /** 400 — generic client-side validation / payload problem. */
  data class InvalidRequest(override val message: String) : DssError

  /** 400 — required query parameter is missing. */
  data class MissingParameter(val name: String) : DssError {
    override val message: String = "Missing $name"
  }

  /** 400 — supplied query parameter is structurally invalid. */
  data class InvalidParameter(val name: String, val detail: String? = null) : DssError {
    override val message: String = if (detail == null) "Invalid $name" else "Invalid $name: $detail"
  }

  /** 401 — no Shopify Admin token resolvable for the shop in question. */
  data object MissingShopifyAdminToken : DssError {
    override val message: String =
      "missing Shopify Admin token: complete OAuth install or persist a token via PUT /stores/api-key"
  }

  /**
   * 401 — Shopify refused the Admin token we hold for the shop. The same status as
   * [MissingShopifyAdminToken] because the remedy is the same: the monolith cannot retry its way
   * out of it, a human has to reinstall the app.
   */
  data class ShopifyAdminTokenRejected(val httpStatus: Int) : DssError {
    override val message: String =
      "Shopify rejected the shop's Admin token (HTTP $httpStatus): the app was uninstalled or the token revoked, reinstall it"
  }

  /**
   * 401 — Shopify refused the refresh token the monolith asked this service to trade, for good: the store has to be
   * reconnected. The one final answer of the token refresh, so it carries a code of its own, which the monolith reads;
   * the bearer check's `401` has none.
   */
  data object ShopifyRefreshTokenRefused : DssError {
    override val message: String =
      "Shopify refused the refresh token for good (expired, used or revoked): the app has to be installed again"
  }

  /**
   * 502 — the shop's token is not in memory and the monolith, which holds every token, could not be asked. Kept apart
   * from [MissingShopifyAdminToken] because it asks for the opposite: that one no retry can fix, this one a retry may.
   */
  data object ShopifyAdminTokenUnavailable : DssError {
    override val message: String = "could not look up the shop's Shopify Admin token at the monolith"
  }

  /**
   * 401 — the embedded page's query, which Shopify signs, failed its HMAC or is too old. Not [InvalidSignature]: what
   * is missing here is proof of who opened the page, which a fresh load from the Shopify admin gives.
   */
  data class UnverifiedEmbeddedRequest(override val message: String) : DssError

  /** 403 — HMAC or signed-state verification failed. Never answered on a monolith-facing route, where no signature is checked. */
  data class InvalidSignature(override val message: String) : DssError

  /**
   * 403 — the token is valid, but the app's grant on the shop lacks a scope the operation needs. Apart from the `401`s
   * because the remedy differs: the merchant re-authorizes the app, which keeps the token, rather than reinstalling it.
   * The monolith reads a `403` as refused and does not retry it. Once the store is re-authorized, it re-enqueues the
   * shipment syncs and replays the newest tracking checkpoint per shipment.
   */
  data class ShopifyAccessScopeMissing(val requiredScopeHandles: List<String>) : DssError {
    override val message: String =
      if (requiredScopeHandles.isEmpty()) {
        "Shopify refused: the app's grant on this shop lacks an access scope; re-authorize the app"
      } else {
        "Shopify refused: the app's grant on this shop lacks the access scope(s) " +
          "${requiredScopeHandles.joinToString(", ")}; re-authorize the app"
      }
  }

  /** 404 — a referenced resource (order, fulfillment, …) does not exist. */
  data class NotFound(override val message: String) : DssError

  /** 413 — the body exceeds `MAX_REQUEST_BODY_BYTES`; the read was aborted before it was buffered. */
  data object PayloadTooLarge : DssError {
    override val message: String = "request body too large"
  }

  /** 502 — upstream call (Shopify Admin, monolith) failed, and the request cannot continue. */
  data class UpstreamFailure(override val message: String) : DssError

  /**
   * 429 — Shopify throttled the shop. [retryAfter] is how long its point bucket needs to be worth asking again, and it
   * travels in the body as well as in `Retry-After`, so a caller pacing itself against the shop's budget waits the
   * right time rather than a guessed backoff.
   */
  data class Throttled(val retryAfter: Duration) : DssError {
    override val message: String = "Shopify throttled this shop"
  }

  /** 500 — a bug. The message is deliberately generic; the details are in the log under the trace id. */
  data object Internal : DssError {
    override val message: String = "internal error"
  }

  /**
   * 500 — the request is fine and nothing upstream failed, but this service cannot answer it correctly: a shop whose
   * data outgrew what the queries load. Not a `502`, which would say Shopify is at fault, and not a `4xx`, which the
   * monolith drops for good; the same generic message as [Internal], with the specifics in the log.
   */
  data object Unsupported : DssError {
    override val message: String = "internal error"
  }

  /**
   * A shipments sync that [cause] stopped part-way. Answered with [cause]'s status and message, and with [report] beside
   * them, because the run may have created fulfillments before it stopped and the caller is owed which.
   */
  data class ShipmentSyncStopped(val cause: DssError, val report: SyncShipmentsWithFulfillmentsResponse) : DssError {
    override val message: String get() = cause.message
  }
}

fun DssError.toHttpStatus(): HttpStatusCode = when (this) {
  is DssError.InvalidRequest,
  is DssError.MissingParameter,
  is DssError.InvalidParameter,
    -> HttpStatusCode.BadRequest

  is DssError.MissingShopifyAdminToken,
  is DssError.ShopifyAdminTokenRejected,
  is DssError.ShopifyRefreshTokenRefused,
  is DssError.UnverifiedEmbeddedRequest,
    -> HttpStatusCode.Unauthorized


  is DssError.InvalidSignature,
  is DssError.ShopifyAccessScopeMissing,
    -> HttpStatusCode.Forbidden

  is DssError.NotFound -> HttpStatusCode.NotFound

  is DssError.PayloadTooLarge -> HttpStatusCode.PayloadTooLarge

  is DssError.UpstreamFailure,
  is DssError.ShopifyAdminTokenUnavailable,
    -> HttpStatusCode.BadGateway

  is DssError.Throttled -> HttpStatusCode.TooManyRequests

  is DssError.Internal,
  is DssError.Unsupported,
    -> HttpStatusCode.InternalServerError

  is DssError.ShipmentSyncStopped -> cause.toHttpStatus()
}

/**
 * The `code` of a refusal that needs the merchant, as the contract's [ShopifyConnectionError] names it: which of the
 * `401`s it is, and the `403`. Null for every other error, which has no code vocabulary on this side yet.
 */
fun DssError.shopifyConnectionCode(): String? = when (this) {
  is DssError.MissingShopifyAdminToken -> SHOPIFY_TOKEN_MISSING_CODE
  is DssError.ShopifyAdminTokenRejected -> SHOPIFY_TOKEN_REJECTED_CODE
  is DssError.ShopifyAccessScopeMissing -> SHOPIFY_ACCESS_SCOPE_MISSING_CODE
  is DssError.ShopifyRefreshTokenRefused -> SHOPIFY_REFRESH_TOKEN_REFUSED_CODE
  is DssError.ShipmentSyncStopped -> cause.shopifyConnectionCode()
  else -> null
}

// The monolith reads these values; its `ShopifyConnectionError` declares the same four.
const val SHOPIFY_TOKEN_MISSING_CODE = "shopify_token_missing"
const val SHOPIFY_TOKEN_REJECTED_CODE = "shopify_token_rejected"
const val SHOPIFY_ACCESS_SCOPE_MISSING_CODE = "shopify_access_scope_missing"
const val SHOPIFY_REFRESH_TOKEN_REFUSED_CODE = "shopify_refresh_token_refused"

/**
 * JSON-error responder for the OpenAPI DSS contract: the monolith's [ApiError] shape, so a client
 * of either service reads one error body. The trace id is ours, from the MDC, so the monolith can
 * quote it back when it logs a refused call.
 * A refusal that needs the merchant answers the same fields as a [ShopifyConnectionError], plus its `code` and, for a
 * missing scope, the scopes as a list, so the monolith reads neither off the message.
 * A stopped shipments sync answers the same fields plus its report, and the code of what stopped it.
 *
 * It goes out through [respondContract], like every other contract body: [ThrottledError] marks `code` and `trace_id`
 * required, and the `ContentNegotiation` config would leave a `null` one out for the monolith to trip over.
 */
suspend fun ApplicationCall.respondError(e: DssError) {
  val retryAfterSeconds = e.throttling()?.retryAfterSeconds()
  retryAfterSeconds?.let { response.headers.append(HttpHeaders.RetryAfter, it.toString()) }
  when (e) {
    is DssError.Throttled -> respondContract(
      ThrottledError.serializer(),
      ThrottledError(error = e.message, code = null, traceId = currentTraceId(), retryAfterSeconds = e.retryAfterSeconds()),
      e.toHttpStatus(),
    )

    is DssError.ShipmentSyncStopped -> respondContract(
      SyncShipmentsWithFulfillmentsFailure.serializer(),
      SyncShipmentsWithFulfillmentsFailure(
        error = e.message,
        code = e.shopifyConnectionCode(),
        traceId = currentTraceId(),
        retryAfterSeconds = retryAfterSeconds,
        shipments = e.report.shipments,
        cancellations = e.report.cancellations,
      ),
      e.toHttpStatus(),
    )

    is DssError.MissingShopifyAdminToken,
    is DssError.ShopifyAdminTokenRejected,
    is DssError.ShopifyAccessScopeMissing,
    is DssError.ShopifyRefreshTokenRefused,
      -> respondContract(
      ShopifyConnectionError.serializer(),
      ShopifyConnectionError(
        error = e.message,
        code = e.shopifyConnectionCode(),
        traceId = currentTraceId(),
        requiredAccessScopes = (e as? DssError.ShopifyAccessScopeMissing)?.requiredScopeHandles,
      ),
      e.toHttpStatus(),
    )

    else -> respondContract(ApiError.serializer(), ApiError(error = e.message, traceId = currentTraceId()), e.toHttpStatus())
  }
}

private fun DssError.throttling(): DssError.Throttled? = when (this) {
  is DssError.Throttled -> this
  is DssError.ShipmentSyncStopped -> cause.throttling()
  else -> null
}

/** Whole seconds, rounded up: waiting a fraction less than the refill would be throttled again. */
private fun DssError.Throttled.retryAfterSeconds(): Int = retryAfter.inWholeSecondsRoundedUp().coerceAtLeast(1)

/** Plain-text error responder, used by OAuth/install routes that render HTML on success. */
suspend fun ApplicationCall.respondTextError(e: DssError) {
  respondText(e.message, status = e.toHttpStatus())
}

/**
 * A wait as whole seconds, the unit the contract and `Retry-After` speak, rounded up: waiting a fraction less than the
 * bucket needs would only be throttled again.
 */
fun Duration.inWholeSecondsRoundedUp(): Int = ceil(toDouble(DurationUnit.SECONDS)).toInt()
