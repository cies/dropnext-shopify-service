package dropnext.dss.handler

import dropnext.dss.lib.monolith.MonolithError
import dropnext.dss.lib.monolith.errorLabel
import dropnext.dss.lib.shopify.graphql.ShopifyError
import dropnext.dss.lib.shopify.graphql.errorLabel
import dropnext.dss.lib.shopify.graphql.needsHumanAction
import dropnext.dss.workflow.WebhookMirrorOutcome
import dropnext.dss.workflow.WebhookSkipReason
import dropnext.dss.workflow.isTransient
import dropnext.dss.workflow.refusesOurKey
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable


/**
 * One verified webhook delivery and what became of it, for the two readers who never see each other's
 * channel: the operator reading the log, and the engineer reading Shopify's delivery log, which keeps
 * the response body of every attempt. Both get the same facts from the same object, so they cannot
 * disagree: [logLine] for the one, [toResponse] for the other, and [logLevel] for how loud the line is.
 */
data class WebhookDeliveryReport(
  val topic: String,
  /** Shopify's `X-Shopify-Webhook-Id`: the same ref on two lines is a redelivery, the only visibility into Shopify's retries. */
  val webhookRef: String?,
  /** Receipt time minus Shopify's `X-Shopify-Triggered-At`, when the header parsed. */
  val lagMillis: Long?,
  val tookMillis: Long,
  val outcome: WebhookMirrorOutcome,
  /**
   * The monolith's answer to a forwarded uninstall: `false` when it left the store as it was (disconnected already, a
   * stale uninstall, a shop it does not know), `null` for every other delivery and an uninstall it was not told of.
   */
  val disconnected: Boolean? = null,
) {

  val outcomeLabel: String
    get() = when (outcome) {
      is WebhookMirrorOutcome.Mirrored -> "mirrored"
      is WebhookMirrorOutcome.Skipped -> "skipped"
      is WebhookMirrorOutcome.ShopifyFailed, is WebhookMirrorOutcome.MonolithFailed,
      is WebhookMirrorOutcome.TokenUnavailable, is WebhookMirrorOutcome.TimedOut, is WebhookMirrorOutcome.Overloaded,
      is WebhookMirrorOutcome.PrivacyRequestNotRecorded,
        -> "failed"
    }

  /** A short, countable name for what failed; never the upstream's message, which may be long or bulky. */
  val errorLabel: String?
    get() = when (val outcome = outcome) {
      is WebhookMirrorOutcome.Mirrored, is WebhookMirrorOutcome.Skipped -> null
      is WebhookMirrorOutcome.ShopifyFailed -> outcome.error.errorLabel
      is WebhookMirrorOutcome.MonolithFailed -> outcome.error.errorLabel
      is WebhookMirrorOutcome.TokenUnavailable -> "token_unavailable"
      is WebhookMirrorOutcome.TimedOut -> "timed_out"
      is WebhookMirrorOutcome.Overloaded -> "overloaded"
      is WebhookMirrorOutcome.PrivacyRequestNotRecorded -> outcome.label
    }

  /** Shopify's `extensions.code` values (`THROTTLED`, `ACCESS_DENIED`): as countable as the label, and they say which Graphql error it was. */
  val graphqlErrorCodes: List<String>
    get() = (shopifyError as? ShopifyError.GraphqlError)?.codes.orEmpty()

  /** The scopes a missing grant needs, for whoever re-authorizes the app: the one thing they have to know. */
  val requiredScopeHandles: List<String>
    get() = (shopifyError as? ShopifyError.AccessDenied)?.requiredScopeHandles.orEmpty()

  private val shopifyError: ShopifyError?
    get() = (outcome as? WebhookMirrorOutcome.ShopifyFailed)?.error

  val skipReasonLabel: String?
    get() = (outcome as? WebhookMirrorOutcome.Skipped)?.reason?.name?.lowercase()

  /**
   * Chosen by what the reader has to do: nothing for a mirrored delivery or a skip that is the normal shape of things,
   * act on a skip that repeats for every delivery of the shop until someone does (no token, no shop), wait for a
   * transient failure (Shopify redelivers it), act for a permanent one (only a human can fix a refused token or a
   * refused order) and for a missing scope, which Shopify redelivers but only the merchant's approval lets through, and
   * for a monolith that refuses our key, which Shopify redelivers but only a fixed key rotation lets through.
   * This is the delivery's summary line, so its level is what an alert reads.
   * Only an access problem reported to the monolith adds a line of its own.
   */
  val logLevel: LogLevel
    get() = when (val outcome = outcome) {
      is WebhookMirrorOutcome.Mirrored -> LogLevel.INFO
      is WebhookMirrorOutcome.Skipped -> outcome.reason.logLevel
      is WebhookMirrorOutcome.ShopifyFailed -> if (outcome.error.needsHumanAction) LogLevel.ERROR else LogLevel.WARN
      is WebhookMirrorOutcome.MonolithFailed -> {
        val refusesOurKey = (outcome.error as? MonolithError.Rejected)?.refusesOurKey == true
        if (outcome.isTransient && !refusesOurKey) LogLevel.WARN else LogLevel.ERROR
      }
      is WebhookMirrorOutcome.TokenUnavailable,
      is WebhookMirrorOutcome.TimedOut, is WebhookMirrorOutcome.Overloaded,
        -> if (outcome.isTransient) LogLevel.WARN else LogLevel.ERROR
      // Shopify redelivers it either way; only a monolith that did not answer, or answered a `5xx`, may heal by itself.
      is WebhookMirrorOutcome.PrivacyRequestNotRecorded -> when (val error = outcome.monolithError) {
        is MonolithError.Transport -> LogLevel.WARN
        is MonolithError.Rejected -> if (error.status >= 500) LogLevel.WARN else LogLevel.ERROR
        is MonolithError.Undecodable, null -> LogLevel.ERROR
      }
    }

  enum class LogLevel { INFO, WARN, ERROR }

  /** The summary line of a delivery, in the `key=value` style Logflare queries are written against. */
  fun logLine(answeredStatus: Int): String = buildString {
    append("Webhook done topic=").append(topic)
    append(" webhookRef=").append(webhookRef ?: "-")
    append(" outcome=").append(outcomeLabel)
    disconnected?.let { append(" disconnected=").append(it) }
    skipReasonLabel?.let { append(" reason=").append(it) }
    errorLabel?.let { append(" transient=").append(outcome.isTransient).append(" error=").append(it) }
    if (graphqlErrorCodes.isNotEmpty()) append(" codes=").append(graphqlErrorCodes.joinToString(","))
    if (requiredScopeHandles.isNotEmpty()) append(" requiredScopes=").append(requiredScopeHandles.joinToString(","))
    lagMillis?.let { append(" lagMs=").append(it) }
    append(" tookMs=").append(tookMillis)
    append(" answered=").append(answeredStatus)
  }

  fun toResponse(traceId: String?): WebhookDeliveryResponse =
    WebhookDeliveryResponse(outcome = outcomeLabel, reason = skipReasonLabel, error = errorLabel, traceId = traceId)
}

/** A skip nobody has to act on is information; one that keeps happening until someone acts is an error. */
private val WebhookSkipReason.logLevel: WebhookDeliveryReport.LogLevel
  get() = when (this) {
    WebhookSkipReason.NO_SHOP_DOMAIN, WebhookSkipReason.NO_ADMIN_TOKEN -> WebhookDeliveryReport.LogLevel.ERROR
    // A replay is worth a look; a late delivery after a quick reinstall is the harmless kind of the same line.
    WebhookSkipReason.NO_RESOURCE_REF, WebhookSkipReason.UNINSTALL_NOT_CONFIRMED -> WebhookDeliveryReport.LogLevel.WARN
    WebhookSkipReason.PRODUCT_GONE, WebhookSkipReason.NO_MAPPABLE_LINES, WebhookSkipReason.TOPIC_NOT_MIRRORED,
      -> WebhookDeliveryReport.LogLevel.INFO
  }

/**
 * The body of a `200` to Shopify. Shopify ignores it but stores it with the delivery, so whoever opens
 * a shop's webhook log in the Partner Dashboard reads why a delivery was skipped or refused, and has
 * the trace id that finds our log line. A transient failure is a `502` with the usual error body.
 */
@Serializable
data class WebhookDeliveryResponse(
  val outcome: String,

  val reason: String? = null,

  val error: String? = null,

  @SerialName("trace_id")
  val traceId: String? = null,
)
