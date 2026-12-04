package dropnext.dss.handler

import dropnext.dss.lib.crypto.SHOP_LINK_TOKEN_LIFETIME
import dropnext.dss.lib.crypto.cspScriptHash
import dropnext.dss.lib.crypto.signShopLinkToken
import dropnext.dss.lib.ktor.DssError
import dropnext.dss.lib.ktor.respondTextError
import dropnext.dss.lib.monolith.MonolithService
import dropnext.dss.lib.shopify.graphql.ShopifyGraphqlServiceFactory
import dropnext.dss.lib.shopify.oauth.adminAppUrl
import dropnext.dss.lib.shopify.webhook.ShopifyHmacVerifierService
import dropnext.dss.lib.slf4j.SHOP_MDC_KEY
import dropnext.dss.lib.slf4j.currentTraceId
import dropnext.dss.lib.slf4j.withMdcEntries
import dropnext.dss.domain.EmbeddedAppState
import dropnext.dss.domain.ShopDomain
import dropnext.dss.domain.ShopifyShopLinkKey
import dropnext.dss.path.Paths
import dropnext.dss.presentation.APP_BRIDGE_SCRIPT_URL
import dropnext.dss.presentation.embeddedAppOAuthScript
import dropnext.dss.presentation.renderEmbeddedAppPage
import dropnext.dss.workflow.embeddedAppStateOf
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLQueryComponent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.util.getOrFail
import java.time.Clock
import java.time.Duration
import java.time.Instant


private val log = KotlinLogging.logger {}

/** How old a load of the embedded page may be: Shopify signs its query when the admin opens the app. */
val EMBEDDED_APP_REQUEST_MAX_AGE: Duration = Duration.ofHours(1)

/** Ktor names no constant for these; the OAuth routes send them too. */
internal const val REFERRER_POLICY_HEADER = "Referrer-Policy"
internal const val CONTENT_SECURITY_POLICY_HEADER = "Content-Security-Policy"

/** Shopify's admin, which frames the page for every shop besides the shop's own domain. */
private const val SHOPIFY_ADMIN_ORIGIN = "https://admin.shopify.com"

/**
 * The public app's embedded page (`/app`), the app's `application_url`. Shopify loads it in the shop's admin with a
 * signed query, which is the only proof of the shop: no session token, no cookie, nothing the browser sends back.
 * Beside it, the way into it from outside the admin (`/admin-app`).
 */
class EmbeddedAppHandlers(
  /** Null for the custom app (`SHOPIFY_APP_CUSTOM`), which has neither route. */
  private val storeFormLink: StoreFormLink?,
  private val appClientId: String,
  private val dssBaseUrl: String,
  /** Where the page links a connected shop to: the retailer portal's root. */
  private val portalUrl: String,
  private val monolithService: MonolithService,
  private val shopifyGraphqlServiceFactory: ShopifyGraphqlServiceFactory,
  private val shopifyHmacVerifierService: ShopifyHmacVerifierService,
  private val clock: Clock,
) {
  private val webhookCallbackUrl = "$dssBaseUrl${Paths.webhooksShopify}"

  suspend fun handleEmbeddedApp(call: ApplicationCall) {
    val storeFormLink = storeFormLink ?: return call.respondTextError(DssError.NotFound("not found"))
    // Every answer, a refusal included: the page's address carries Shopify's signed query.
    call.response.header(HttpHeaders.CacheControl, "no-store")
    call.response.header(REFERRER_POLICY_HEADER, "no-referrer")
    val shop = verifiedShop(call) ?: run {
      // No verified shop to name, but Shopify's admin may still frame the refusal: the merchant then reads it, rather
      // than the browser's own page for a frame it refused to show.
      call.response.header(CONTENT_SECURITY_POLICY_HEADER, "frame-ancestors $SHOPIFY_ADMIN_ORIGIN")
      return call.respondTextError(DssError.UnverifiedEmbeddedRequest("Open the app from your Shopify admin again."))
    }
    withMdcEntries(SHOP_MDC_KEY to shop.normalizedShopifyHost) {
      val state = embeddedAppStateOf(shop, monolithService, shopifyGraphqlServiceFactory, webhookCallbackUrl)
      log.info { "Embedded page shown state=${state.logLabel()}" }
      val installUrl = "$dssBaseUrl${Paths.install}?shop=${shop.normalizedShopifyHost.encodeURLQueryComponent()}"
      call.response.header(CONTENT_SECURITY_POLICY_HEADER, contentSecurityPolicy(shop, state, installUrl))
      val storeFormUrl = storeFormLink.forShop(shop)
      val page = renderEmbeddedAppPage(state, shop, appClientId, portalUrl, installUrl, storeFormUrl, currentTraceId())
      val status = if (state == EmbeddedAppState.Unavailable) HttpStatusCode.ServiceUnavailable else HttpStatusCode.OK
      call.respondText(page, ContentType.Text.Html, status)
    }
  }

  /**
   * Redirects to the app in the shop's admin, whose address carries the app's client id, which only this service holds:
   * the monolith links here to reconnect a store and after a store is saved, and Shopify then loads [handleEmbeddedApp].
   * The shop is validated as `/install` validates it, so no other host is ever redirected to. It names a shop and
   * nothing more, so it needs no signature: whoever opens it lands on Shopify's admin, which asks them to sign in.
   */
  suspend fun handleAdminApp(call: ApplicationCall) {
    if (storeFormLink == null) return call.respondTextError(DssError.NotFound("not found"))
    val rawShop = call.request.queryParameters.getOrFail("shop")
    val shop = call.shopDomainOrRespondText(rawShop, "shop") ?: return
    call.respondRedirect(shop.adminAppUrl(appClientId))
  }

  /**
   * The shop of a query whose HMAC is Shopify's (every parameter but `hmac` and `signature`, sorted, as the OAuth
   * callback is signed) and whose `timestamp` is at most [EMBEDDED_APP_REQUEST_MAX_AGE] away from now. An `id_token`
   * Shopify may add is covered by the HMAC and otherwise ignored.
   */
  private fun verifiedShop(call: ApplicationCall): ShopDomain? {
    val params = call.request.queryParameters
    val hmac = params["hmac"] ?: return null
    if (!shopifyHmacVerifierService.verifySignedQuery(params, hmac)) return null
    val signedAt = params["timestamp"]?.toLongOrNull()?.let(Instant::ofEpochSecond) ?: return null
    val age = Duration.between(signedAt, clock.instant()).abs()
    if (age > EMBEDDED_APP_REQUEST_MAX_AGE) return null
    return params["shop"]?.let(ShopDomain::parse)
  }

  /**
   * Shopify's iframe protection: the page may be framed by the shop's own admin and Shopify's, and by nothing else, on
   * every answer. Scripts: App Bridge, and the one line that leaves the iframe, by its hash.
   */
  private fun contentSecurityPolicy(shop: ShopDomain, state: EmbeddedAppState, installUrl: String): String {
    val oauthScript =
      if (state == EmbeddedAppState.StartOAuth) " '${cspScriptHash(embeddedAppOAuthScript(installUrl))}'"
      else ""
    return "frame-ancestors https://${shop.normalizedShopifyHost} $SHOPIFY_ADMIN_ORIGIN; " +
      "script-src ${APP_BRIDGE_SCRIPT_URL.substringBeforeLast('/')}/$oauthScript"
  }
}

private fun EmbeddedAppState.logLabel(): String = when (this) {
  is EmbeddedAppState.Connected -> "connected"
  EmbeddedAppState.AwaitingClaim -> "awaiting_claim"
  EmbeddedAppState.StartOAuth -> "start_oauth"
  EmbeddedAppState.Unavailable -> "unavailable"
}

/**
 * The retailer portal's page that adds a store from a pending installation ([storeFormUrl]), with a shop link token that
 * proves the shop for [SHOP_LINK_TOKEN_LIFETIME]; it signs nobody in. Minted on each load of the embedded page, from
 * Shopify's signed query, so a merchant who comes back after closing the tab gets a fresh one.
 */
class StoreFormLink(
  private val storeFormUrl: String,
  private val shopLinkKey: ShopifyShopLinkKey,
  private val clock: Clock,
) {
  fun forShop(shop: ShopDomain): String {
    val token = signShopLinkToken(shop.subdomainOnly, clock.instant() + SHOP_LINK_TOKEN_LIFETIME, shopLinkKey.value)
    return "$storeFormUrl?token=$token"
  }
}
