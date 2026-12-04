package dropnext.dss.handler

import dropnext.dss.lib.monolith.MonolithError
import dropnext.dss.lib.monolith.MonolithErrorBody
import dropnext.dss.lib.shopify.graphql.ShopifyError
import dropnext.dss.workflow.WebhookMirrorOutcome
import dropnext.dss.workflow.WebhookSkipReason
import org.junit.jupiter.api.Test


/**
 * The log line and the response body are two renderings of one report, so both are pinned here
 * against the same outcomes; the level is pinned because it is what an alert is written against.
 */
class WebhookDeliveryReportTest {

  private fun report(outcome: WebhookMirrorOutcome, lagMillis: Long? = 840L) =
    WebhookDeliveryReport(
      topic = "orders/create",
      webhookRef = WEBHOOK_REF,
      lagMillis = lagMillis,
      tookMillis = 612L,
      outcome = outcome,
    )

  @Test
  fun `a mirrored delivery is an info line with the lag and the duration`() {
    val report = report(WebhookMirrorOutcome.Mirrored)
    assert(report.logLevel == WebhookDeliveryReport.LogLevel.INFO)
    assert(report.logLine(200) == "$LINE_START outcome=mirrored lagMs=840 tookMs=612 answered=200")
    assert(report.toResponse("trace-1") == WebhookDeliveryResponse(outcome = "mirrored", traceId = "trace-1"))
  }

  @Test
  fun `a skipped delivery names its reason in both renderings`() {
    val report = report(WebhookMirrorOutcome.Skipped(WebhookSkipReason.TOPIC_NOT_MIRRORED), lagMillis = null)
    assert(report.logLevel == WebhookDeliveryReport.LogLevel.INFO)
    // No `lagMs` at all: a delivery without a readable trigger time has no lag to report, not a zero one.
    assert(report.logLine(200) == "$LINE_START outcome=skipped reason=topic_not_mirrored tookMs=612 answered=200")
    assert(report.toResponse(null) == WebhookDeliveryResponse(outcome = "skipped", reason = "topic_not_mirrored"))
  }

  /** The summary is the one line a delivery leaves, so a skip that repeats until someone acts has to be loud there. */
  @Test
  fun `a skip that needs a human is an error line, one worth a look a warning, the rest information`() {
    assert(report(WebhookMirrorOutcome.Skipped(WebhookSkipReason.NO_ADMIN_TOKEN)).logLevel == WebhookDeliveryReport.LogLevel.ERROR)
    assert(report(WebhookMirrorOutcome.Skipped(WebhookSkipReason.NO_SHOP_DOMAIN)).logLevel == WebhookDeliveryReport.LogLevel.ERROR)
    assert(report(WebhookMirrorOutcome.Skipped(WebhookSkipReason.NO_RESOURCE_REF)).logLevel == WebhookDeliveryReport.LogLevel.WARN)
    assert(report(WebhookMirrorOutcome.Skipped(WebhookSkipReason.PRODUCT_GONE)).logLevel == WebhookDeliveryReport.LogLevel.INFO)
    assert(report(WebhookMirrorOutcome.Skipped(WebhookSkipReason.NO_MAPPABLE_LINES)).logLevel == WebhookDeliveryReport.LogLevel.INFO)
  }

  @Test
  fun `a transient failure is a warning that says Shopify was asked to redeliver`() {
    val report = report(WebhookMirrorOutcome.MonolithFailed(MonolithError.Transport("connection refused")))
    assert(report.logLevel == WebhookDeliveryReport.LogLevel.WARN)
    assert(
      report.logLine(502) ==
        "$LINE_START outcome=failed transient=true error=monolith_transport lagMs=840 tookMs=612 answered=502",
    )
  }

  @Test
  fun `a permanent failure is an error, since only a human can fix it`() {
    val refused = MonolithError.Rejected(400, "bad", MonolithErrorBody(message = "bad", code = null, monolithTraceId = null))
    val report = report(WebhookMirrorOutcome.MonolithFailed(refused))
    assert(report.logLevel == WebhookDeliveryReport.LogLevel.ERROR)
    assert(report.logLine(200) == "$LINE_START outcome=failed transient=false error=monolith_400 lagMs=840 tookMs=612 answered=200")
    assert(report.toResponse("trace-2") == WebhookDeliveryResponse(outcome = "failed", error = "monolith_400", traceId = "trace-2"))
  }

  @Test
  fun `the error label names the Shopify failure class and status, never its message`() {
    val throttled = report(WebhookMirrorOutcome.ShopifyFailed(ShopifyError.HttpError(429)))
    assert(throttled.errorLabel == "shopify_http_429")
    val rejected = report(WebhookMirrorOutcome.ShopifyFailed(ShopifyError.TokenRejected(401)))
    assert(rejected.errorLabel == "shopify_token_rejected")
    assert(rejected.logLevel == WebhookDeliveryReport.LogLevel.ERROR)
    val gone = report(WebhookMirrorOutcome.ShopifyFailed(ShopifyError.NotFound("order 1 not found")))
    assert(gone.errorLabel == "shopify_not_found")
    assert("order 1 not found" !in gone.logLine(200))
    val truncated = report(WebhookMirrorOutcome.ShopifyFailed(ShopifyError.Truncated("product.variants", 100)))
    assert(truncated.errorLabel == "shopify_truncated")
    // No redelivery loads a different page, so Shopify must not be asked to try again.
    assert(truncated.logLevel == WebhookDeliveryReport.LogLevel.ERROR)
    assert("transient=false" in truncated.logLine(200))
  }

  /** Neither was refused: the token source did not answer, or the work did not finish in time. Shopify is asked to redeliver both. */
  @Test
  fun `an unavailable token and a blown time budget are transient failures with their own labels`() {
    val unavailable = report(WebhookMirrorOutcome.TokenUnavailable)
    assert(unavailable.logLevel == WebhookDeliveryReport.LogLevel.WARN)
    assert(
      unavailable.logLine(502) ==
        "$LINE_START outcome=failed transient=true error=token_unavailable lagMs=840 tookMs=612 answered=502",
    )
    assert(
      report(WebhookMirrorOutcome.TimedOut).logLine(502) ==
        "$LINE_START outcome=failed transient=true error=timed_out lagMs=840 tookMs=612 answered=502",
    )
    assert(
      report(WebhookMirrorOutcome.Overloaded).logLine(502) ==
        "$LINE_START outcome=failed transient=true error=overloaded lagMs=840 tookMs=612 answered=502",
    )
    assert(report(WebhookMirrorOutcome.Overloaded).logLevel == WebhookDeliveryReport.LogLevel.WARN)
  }

  @Test
  fun `a Graphql failure's codes are on the log line, and a permanent one is an error`() {
    val tooCostly = report(WebhookMirrorOutcome.ShopifyFailed(ShopifyError.GraphqlError("Too costly", codes = listOf("MAX_COST_EXCEEDED"))))
    assert(tooCostly.logLevel == WebhookDeliveryReport.LogLevel.ERROR)
    assert(
      tooCostly.logLine(200) ==
        "$LINE_START outcome=failed transient=false error=shopify_graphql codes=MAX_COST_EXCEEDED lagMs=840 tookMs=612 answered=200",
    )
    assert(tooCostly.toResponse(null) == WebhookDeliveryResponse(outcome = "failed", error = "shopify_graphql"))
  }

  /** Shopify redelivers it, but only the merchant's approval makes a redelivery go differently: someone has to act. */
  @Test
  fun `a missing access scope is transient, an error, and names the scopes it needs`() {
    val denied = ShopifyError.AccessDenied("Access denied", listOf("read_orders", "write_merchant_managed_fulfillment_orders"))
    val report = report(WebhookMirrorOutcome.ShopifyFailed(denied))
    assert(report.logLevel == WebhookDeliveryReport.LogLevel.ERROR)
    assert(
      report.logLine(502) ==
        "$LINE_START outcome=failed transient=true error=shopify_access_denied " +
        "requiredScopes=read_orders,write_merchant_managed_fulfillment_orders lagMs=840 tookMs=612 answered=502",
    )
    assert(report.toResponse(null) == WebhookDeliveryResponse(outcome = "failed", error = "shopify_access_denied"))
  }

  /** A `200`, because no redelivery goes differently before a deploy; an error, because someone has to make that deploy. */
  @Test
  fun `a denied scope the install does not ask for is permanent and an error`() {
    val denied = ShopifyError.AccessDenied("Access denied", listOf("read_customers"))
    val report = report(WebhookMirrorOutcome.ShopifyFailed(denied))
    assert(report.logLevel == WebhookDeliveryReport.LogLevel.ERROR)
    assert(
      report.logLine(200) ==
        "$LINE_START outcome=failed transient=false error=shopify_access_denied " +
        "requiredScopes=read_customers lagMs=840 tookMs=612 answered=200",
    )
  }

  /** Transient, so Shopify redelivers once the keys agree again; an error, because a key rotation went wrong. */
  @Test
  fun `a monolith that refuses our key is transient and an error`() {
    val refused = MonolithError.Rejected(401, "no", MonolithErrorBody(message = null, code = null, monolithTraceId = null))
    val report = report(WebhookMirrorOutcome.MonolithFailed(refused))
    assert(report.logLevel == WebhookDeliveryReport.LogLevel.ERROR)
    assert(report.logLine(502) == "$LINE_START outcome=failed transient=true error=monolith_401 lagMs=840 tookMs=612 answered=502")
  }

  @Test
  fun `a missing access scope Shopify named no handle for leaves the scopes off the line`() {
    val report = report(WebhookMirrorOutcome.ShopifyFailed(ShopifyError.AccessDenied("Access denied", emptyList())))
    assert(
      report.logLine(502) ==
        "$LINE_START outcome=failed transient=true error=shopify_access_denied lagMs=840 tookMs=612 answered=502",
    )
  }

  @Test
  fun `an unreadable Shopify answer is labeled without the body its decoder quoted`() {
    val unreadable = report(WebhookMirrorOutcome.ShopifyFailed(ShopifyError.Undecodable("JSON input: {\"email\":\"jane@example.com\"}")))
    assert(unreadable.errorLabel == "shopify_undecodable")
    assert("jane@example.com" !in unreadable.logLine(200))
  }

  @Test
  fun `a delivery without a shop domain or a webhook id still renders`() {
    val report = report(WebhookMirrorOutcome.Skipped(WebhookSkipReason.NO_SHOP_DOMAIN)).copy(webhookRef = null)
    assert(
      report.logLine(200) ==
        "Webhook done topic=orders/create webhookRef=- outcome=skipped reason=no_shop_domain lagMs=840 tookMs=612 answered=200",
    )
  }

  /**
   * A privacy request is never acknowledged unrecorded, so it is always transient; only a monolith that did not answer,
   * or answered a `5xx`, may heal without a human, and every other cause is an error.
   */
  @Test
  fun `a privacy request not recorded is transient, a warning only for a monolith outage`() {
    val outage = report(WebhookMirrorOutcome.PrivacyRequestNotRecorded("monolith_transport", MonolithError.Transport("down")))
    val refused = MonolithError.Rejected(400, "no", MonolithErrorBody(message = null, code = null, monolithTraceId = null))
    val refusal = report(WebhookMirrorOutcome.PrivacyRequestNotRecorded("monolith_400", refused))
    val noWebhookRef = report(WebhookMirrorOutcome.PrivacyRequestNotRecorded("no_webhook_ref"))

    assert(outage.logLevel == WebhookDeliveryReport.LogLevel.WARN)
    assert(refusal.logLevel == WebhookDeliveryReport.LogLevel.ERROR)
    assert(noWebhookRef.logLevel == WebhookDeliveryReport.LogLevel.ERROR)
    assert(refusal.logLine(502) == "$LINE_START outcome=failed transient=true error=monolith_400 lagMs=840 tookMs=612 answered=502")
    assert(noWebhookRef.toResponse(null).error == "no_webhook_ref")
  }
}

private const val WEBHOOK_REF = "b54557e4-0f2d-4d7c-8c45-8d2a5c4d6f7e"

/** What every line of [WebhookDeliveryReportTest] opens with; each case spells out the rest, which is what it is about. */
private const val LINE_START = "Webhook done topic=orders/create webhookRef=$WEBHOOK_REF"
