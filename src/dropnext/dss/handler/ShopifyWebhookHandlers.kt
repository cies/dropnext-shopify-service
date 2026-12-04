package dropnext.dss.handler

import dropnext.dss.domain.ShopDomain
import dropnext.dss.domain.ShopifyWebhookRef
import dropnext.dss.lib.ktor.DssError
import dropnext.dss.lib.ktor.MAX_CONCURRENT_REQUESTS_PER_HOST
import dropnext.dss.lib.ktor.respondError
import dropnext.dss.lib.ktor.toHttpStatus
import dropnext.dss.lib.monolith.MonolithService
import dropnext.dss.lib.shopify.graphql.ShopifyGraphqlService
import dropnext.dss.lib.shopify.graphql.ShopifyGraphqlServiceFactory
import dropnext.dss.lib.shopify.token.ShopLookup
import dropnext.dss.lib.shopify.token.ShopTokenStore
import dropnext.dss.lib.shopify.webhook.ShopifyHmacVerifierService
import dropnext.dss.lib.shopify.webhook.ShopifyPrivacyRequestPayload
import dropnext.dss.lib.shopify.webhook.ShopifyPrivacyRequestReading
import dropnext.dss.lib.shopify.webhook.ShopifyWebhookTopic
import dropnext.dss.lib.shopify.webhook.graphqlResourceRefFromShopifyWebhook
import dropnext.dss.lib.shopify.webhook.productRefFromProductWebhook
import dropnext.dss.lib.shopify.webhook.shopDomainFromAppUninstalledWebhook
import dropnext.dss.lib.shopify.webhook.shopDomainFromWebhook
import dropnext.dss.lib.shopify.webhook.shopRefFromAppUninstalledWebhook
import dropnext.dss.lib.shopify.webhook.shopifyPrivacyRequestFromWebhook
import dropnext.dss.lib.slf4j.SHOP_MDC_KEY
import dropnext.dss.lib.slf4j.currentTraceId
import dropnext.dss.lib.slf4j.withMdcEntries
import dropnext.dss.workflow.UnknownProductStatusWarning
import dropnext.dss.workflow.WebhookMirrorOutcome
import dropnext.dss.workflow.WebhookSkipReason
import dropnext.dss.workflow.deleteShopifyProductFromMonolith
import dropnext.dss.workflow.forwardAppUninstallToMonolith
import dropnext.dss.workflow.forwardShopifyPrivacyRequestToMonolith
import dropnext.dss.workflow.isTransient
import dropnext.dss.workflow.reportShopifyAccessProblem
import dropnext.dss.workflow.syncShopifyOrderToMonolith
import dropnext.dss.workflow.syncShopifyProductToMonolith
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import java.time.Clock
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.sync.Semaphore


private val log = KotlinLogging.logger {}

/**
 * How long the work behind one delivery may take. Shopify waits five seconds for an answer and counts one that does not
 * come as a failed delivery, the same as a `5xx`. Four seconds leaves the fifth for reading and verifying the body, for a
 * monolith write's [WEBHOOK_WRITE_GRACE] and for the answer's way back. Past it the work is cancelled and the answer is a
 * `502`: what Shopify would have recorded anyway, and what gets the delivery sent again. Whatever the cancelled work
 * already did in the monolith is safe to repeat.
 */
val WEBHOOK_MIRROR_BUDGET: Duration = 4.seconds

/**
 * How long a monolith write already sent may run past [WEBHOOK_MIRROR_BUDGET]. Canceling it would throw away what the
 * monolith may just have committed and ask for a redelivery; one that lands in the grace is answered `200`, most likely
 * still inside Shopify's five seconds (and if not, the redelivery finds the work done). Reads get no grace: nothing has
 * changed yet, and past the budget there is no time left for the write that would follow them.
 */
val WEBHOOK_WRITE_GRACE: Duration = 700.milliseconds

/**
 * How many deliveries may be mirrored at once. A mirror holds at most one call to Shopify and one to the monolith at a
 * time, so admitting more of them than the client lets through to one host only queues the rest on the dispatcher,
 * where each holds its delivery open until [WEBHOOK_MIRROR_BUDGET] cancels it: a bulk product edit, thousands of
 * deliveries in a minute, would fail them all and have them all redelivered into the same wall. A delivery that finds
 * no slot is answered `502` before any work, and Shopify's growing redelivery interval spreads the burst out.
 */
const val MAX_CONCURRENT_MIRRORS: Int = MAX_CONCURRENT_REQUESTS_PER_HOST

/**
 * How often a monolith call made for a webhook is repeated. The monolith client's three retries wait half a second,
 * one and two before each attempt: most of [WEBHOOK_MIRROR_BUDGET] spent on a monolith that answered a `5xx` three
 * times, for a `502` either way, while Shopify's redelivery is the retry that fits. One repeat stays, since it absorbs
 * a dropped connection at once, which a redelivery minutes later need not.
 */
const val WEBHOOK_MONOLITH_MAX_RETRIES: Int = 1

/**
 * The one inbound Shopify webhook endpoint: verifies the body signature, resolves the shop and its
 * service, and dispatches on the topic to the workflow that mirrors the change into the monolith.
 * The answer is chosen from the outcome.
 * A `200` is for whatever a redelivery could not improve: done, nothing to do, a token or a request that is refused.
 * A `502` is for Shopify or the monolith not answering or answering a `5xx`, for a scope the grant lacks,
 * and for a monolith that refuses our key.
 * Shopify's own redelivery, up to eight times in four hours, is then the retry.
 * Every verified delivery ends in one [WebhookDeliveryReport]:
 * its summary line in the log, at the level the outcome asks for, and the response body.
 * Nothing here logs an outcome a second time.
 * An access problem reported to the monolith adds the report's own line.
 *
 * [mirrorSlots] bounds how many deliveries are being mirrored at once ([MAX_CONCURRENT_MIRRORS]); a delivery that finds
 * none free is answered `502` without work.
 */
class ShopifyWebhookHandlers(
  private val shopifyGraphqlServiceFactory: ShopifyGraphqlServiceFactory,
  /** Only for an uninstall, which forgets the shop's tokens; tokens are resolved through the factory. */
  private val shopTokens: ShopTokenStore,
  private val monolithService: MonolithService,
  private val shopifyHmacVerifierService: ShopifyHmacVerifierService,
  private val unknownProductStatusWarning: UnknownProductStatusWarning,
  private val mirrorBudget: Duration = WEBHOOK_MIRROR_BUDGET,
  private val writeGrace: Duration = WEBHOOK_WRITE_GRACE,
  private val mirrorSlots: Semaphore = Semaphore(MAX_CONCURRENT_MIRRORS),
  /** What `lagMs` is measured against. Injectable so a test can assert the value rather than only its presence. */
  private val clock: Clock = Clock.systemUTC(),
  /** What `tookMs` is measured with: monotonic, so a clock step cannot make a delivery look instant or eternal. */
  private val timeSource: TimeSource = TimeSource.Monotonic,
) {

  suspend fun handleShopifyWebhook(call: ApplicationCall) {
    val receivedAt = clock.instant()
    val started = timeSource.markNow()
    val hmacHeader = call.request.headers["X-Shopify-Hmac-Sha256"]
    val topic = ShopifyWebhookTopic.parse(call.request.headers["X-Shopify-Topic"])
    val shopDomainHeader = call.request.headers["X-Shopify-Shop-Domain"]
    val body = call.receive<ByteArray>()
    if (!shopifyHmacVerifierService.verifyWebhook(hmacHeader, body)) {
      // The one line an operator gets for a delivery that was never acted on: a rotated app secret,
      // a subscription left behind by another app, or a forged call all look the same from here.
      log.warn {
        "Webhook rejected: HMAC mismatch topic=${topic.raw} shopDomainHeader=$shopDomainHeader " +
          "hmacHeaderPresent=${hmacHeader != null} bodyBytes=${body.size}"
      }
      call.respond(HttpStatusCode.Unauthorized)
      return
    }
    val bodyString = body.decodeToString()
    log.debug { "Webhook verified topic=${topic.raw} shopDomainHeader=$shopDomainHeader bodyBytes=${body.size}" }

    // An uninstall's body is the shop itself, and a compliance topic's names it, and the HMAC covers the body alone:
    // their shop is read where it is proven. Every other topic's body names no shop, so there the header has to do.
    val privacyRequest = (topic as? ShopifyWebhookTopic.Compliance)?.let { shopifyPrivacyRequestFromWebhook(it, bodyString) }
    val shop = when (topic) {
      ShopifyWebhookTopic.AppUninstalled -> shopDomainFromAppUninstalledWebhook(bodyString)
      is ShopifyWebhookTopic.Compliance -> (privacyRequest as? ShopifyPrivacyRequestReading.Read)?.payload?.shop
      else -> shopDomainFromWebhook(shopDomainHeader, bodyString)
    }
    if (topic is ShopifyWebhookTopic.Compliance && shop != null) warnOfAnotherShopInTheHeader(topic, shop, shopDomainHeader)
    val delivery = WebhookDelivery(
      webhookRef = call.request.headers["X-Shopify-Webhook-Id"]?.let(::ShopifyWebhookRef),
      triggeredAt = call.request.headers["X-Shopify-Triggered-At"]?.let(::parseTriggeredAt),
      receivedAt = receivedAt,
    )
    // Every line from here on names the shop as a field, the workflow's and the clients' included. The rejection above
    // does not: its shop header was never verified.
    withMdcEntries(SHOP_MDC_KEY to shop?.normalizedShopifyHost) {
      val outcome = when {
        // A compliance request is never acknowledged unrecorded: a redelivery is the only way it may yet be.
        privacyRequest is ShopifyPrivacyRequestReading.Unreadable ->
          WebhookMirrorOutcome.PrivacyRequestNotRecorded(privacyRequest.label)
        shop == null -> WebhookMirrorOutcome.Skipped(WebhookSkipReason.NO_SHOP_DOMAIN)
        !mirrorSlots.tryAcquire() -> WebhookMirrorOutcome.Overloaded
        else -> try {
          val mirrorStarted = timeSource.markNow()
          val mirrored = mirrorWithinBudget(monolithService, mirrorBudget, writeGrace) { monolith ->
            mirror(topic, shop, bodyString, delivery, monolith, (privacyRequest as? ShopifyPrivacyRequestReading.Read)?.payload)
          }
          if (mirrored is WebhookMirrorOutcome.ShopifyFailed) {
            // After the mirror's own work, in what is left of its budget: the report competes with nothing, and the
            // answer to Shopify stays what the outcome says, whatever the monolith made of the report.
            val left = mirrorBudget - mirrorStarted.elapsedNow()
            reportShopifyAccessProblem(monolithService, shop, mirrored.error, "${topic.raw} webhook", clock.instant(), left)
          }
          mirrored
        } finally {
          mirrorSlots.release()
        }
      }

      val report = WebhookDeliveryReport(
        topic = topic.raw,
        webhookRef = delivery.webhookRef?.value,
        lagMillis = delivery.triggeredAt?.let { receivedAt.toEpochMilli() - it.toEpochMilli() },
        tookMillis = started.elapsedNow().inWholeMilliseconds,
        outcome = outcome,
        disconnected = delivery.disconnected,
      )
      val answer = if (outcome.isTransient) DssError.UpstreamFailure("not mirrored, please redeliver") else null
      val line = report.logLine(answeredStatus = answer?.toHttpStatus()?.value ?: HttpStatusCode.OK.value)
      when (report.logLevel) {
        WebhookDeliveryReport.LogLevel.INFO -> log.info { line }
        WebhookDeliveryReport.LogLevel.WARN -> log.warn { line }
        WebhookDeliveryReport.LogLevel.ERROR -> log.error { line }
      }
      if (answer != null) call.respondError(answer) else call.respond(HttpStatusCode.OK, report.toResponse(currentTraceId()))
    }
  }


  // The Shopify service is resolved per branch: a delete needs none (the product is gone and the
  // body carries its id), and a shop without a token must not lose its deletes.
  private suspend fun mirror(
    topic: ShopifyWebhookTopic,
    shop: ShopDomain,
    bodyString: String,
    delivery: WebhookDelivery,
    monolith: MonolithService,
    privacyRequest: ShopifyPrivacyRequestPayload?,
  ): WebhookMirrorOutcome =
    when (topic) {
      ShopifyWebhookTopic.ProductsCreate, ShopifyWebhookTopic.ProductsUpdate -> withShopifyService(shop) { shopify ->
        val gid = graphqlResourceRefFromShopifyWebhook(topic.raw, bodyString) ?: return skipped(WebhookSkipReason.NO_RESOURCE_REF)
        syncShopifyProductToMonolith(shopify, monolith, gid, unknownProductStatusWarning)
      }

      ShopifyWebhookTopic.ProductsDelete -> {
        val productRef = productRefFromProductWebhook(bodyString) ?: return skipped(WebhookSkipReason.NO_RESOURCE_REF)
        deleteShopifyProductFromMonolith(monolith, shop, productRef)
      }

      ShopifyWebhookTopic.OrdersCreate -> withShopifyService(shop) { shopify ->
        val gid = graphqlResourceRefFromShopifyWebhook(topic.raw, bodyString) ?: return skipped(WebhookSkipReason.NO_RESOURCE_REF)
        syncShopifyOrderToMonolith(shopify, monolith, gid, topic.raw)
      }

      // Needs no Admin token to act on, as Shopify revoked it; the workflow asks Shopify whether it did.
      ShopifyWebhookTopic.AppUninstalled -> {
        val uninstalledAt = delivery.triggeredAt ?: run {
          log.warn { "app/uninstalled without a readable X-Shopify-Triggered-At: the receipt time stands in" }
          delivery.receivedAt
        }
        // The contract requires a ref, so a placeholder stands in; Shopify always sends one, so a human should look.
        val webhookRef = delivery.webhookRef ?: run {
          log.error { "app/uninstalled without an X-Shopify-Webhook-Id: a forward names it webhookRef=-" }
          ShopifyWebhookRef("-")
        }
        val shopRef = shopRefFromAppUninstalledWebhook(bodyString)
        val forward = forwardAppUninstallToMonolith(
          shopTokens, shopifyGraphqlServiceFactory, monolith, shop, shopRef, uninstalledAt, webhookRef,
        )
        delivery.disconnected = forward.disconnected
        forward.outcome
      }

      // Needs no Admin token: a shop/redact comes for a shop whose token is long revoked.
      is ShopifyWebhookTopic.Compliance -> {
        // The ref is what makes a redelivery idempotent at the monolith, and Shopify always sends one.
        val webhookRef = delivery.webhookRef ?: return WebhookMirrorOutcome.PrivacyRequestNotRecorded("no_webhook_ref")
        val payload = checkNotNull(privacyRequest) { "A compliance delivery is mirrored only once its body was read" }
        forwardShopifyPrivacyRequestToMonolith(monolith, topic, payload, webhookRef)
      }

      is ShopifyWebhookTopic.Other -> skipped(WebhookSkipReason.TOPIC_NOT_MIRRORED)
    }

  private fun skipped(reason: WebhookSkipReason) = WebhookMirrorOutcome.Skipped(reason)

  /** The signed body's shop is the one acted on; a header naming another changes nothing, but is worth a look. */
  private fun warnOfAnotherShopInTheHeader(topic: ShopifyWebhookTopic, shop: ShopDomain, shopDomainHeader: String?) {
    val headerShop = shopDomainHeader?.let(ShopDomain::parse) ?: return
    if (headerShop == shop) return
    log.warn { "Webhook header names another shop than its signed body: topic=${topic.raw} bodyShop=$shop headerShop=$headerShop" }
  }

  /**
   * Runs [block] with the shop's Graphql service. A shop without a token is skipped; the delivery's summary line, at
   * error level, is what the operator gets. A token the monolith could not be asked for is a failure Shopify is asked
   * to redeliver instead: the shop may well have one, and acknowledging the delivery would lose it.
   */
  private suspend inline fun withShopifyService(
    shop: ShopDomain,
    block: (ShopifyGraphqlService) -> WebhookMirrorOutcome,
  ): WebhookMirrorOutcome =
    when (val lookup = shopifyGraphqlServiceFactory.forShop(shop)) {
      is ShopLookup.Found -> block(lookup.value)
      ShopLookup.Missing -> skipped(WebhookSkipReason.NO_ADMIN_TOKEN)
      // The lookup has logged the monolith's failure.
      ShopLookup.Unavailable -> WebhookMirrorOutcome.TokenUnavailable
    }
}


/** Shopify sends `X-Shopify-Triggered-At` as ISO-8601; an unparseable value costs the lag and the time, not the delivery. */
private fun parseTriggeredAt(triggeredAt: String): Instant? = runCatching { Instant.parse(triggeredAt.trim()) }.getOrNull()

/**
 * What a delivery's headers say about it, and what a mirror learned that its summary line reports.
 * [disconnected] is the monolith's answer to an uninstall, written by the mirror and read once it is done.
 */
private class WebhookDelivery(val webhookRef: ShopifyWebhookRef?, val triggeredAt: Instant?, val receivedAt: Instant) {
  @Volatile
  var disconnected: Boolean? = null
}
