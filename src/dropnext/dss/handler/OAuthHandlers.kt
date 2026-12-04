package dropnext.dss.handler

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import dropnext.dss.domain.MonolithPersistOutcome
import dropnext.dss.lib.ktor.DssError
import dropnext.dss.lib.ktor.respondTextError
import dropnext.dss.lib.monolith.MonolithService
import dropnext.dss.lib.shopify.graphql.ShopifyGraphqlServiceFactory
import dropnext.dss.lib.shopify.oauth.ShopifyOAuthService
import dropnext.dss.lib.shopify.oauth.adminAppUrl
import dropnext.dss.lib.shopify.token.ShopLookup
import dropnext.dss.lib.shopify.token.ShopTokenStore
import dropnext.dss.lib.shopify.webhook.ShopifyHmacVerifierService
import dropnext.dss.lib.slf4j.SHOP_MDC_KEY
import dropnext.dss.lib.slf4j.currentTraceId
import dropnext.dss.lib.slf4j.withMdcEntries
import dropnext.dss.path.Paths
import dropnext.dss.presentation.renderOAuthInstallPage
import dropnext.dss.workflow.installShop
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.util.getOrFail


private val log = KotlinLogging.logger {}

/**
 * Handlers for the Shopify install / OAuth-callback flow. The callback verifies what Shopify sent
 * (HMAC, signed state), exchanges the code, and leaves the rest of the installation to
 * [installShop]. Failures in this flow are plain-text errors, not JSON: a merchant's browser is
 * what reads them.
 */
class OAuthHandlers(
  private val dssBaseUrl: String,
  /** Where the install page sends the merchant on: the retailer portal's root. */
  private val portalUrl: String,
  /**
   * `SHOPIFY_APP_CUSTOM`: the custom app's callback stores the token on an existing store. The public app's holds the
   * install for a retailer to claim, and sends the browser on to the app in the shop's admin, under [appClientId].
   */
  private val appCustom: Boolean,
  private val appClientId: String,
  private val shopifyOAuthService: ShopifyOAuthService,
  private val shopifyGraphqlServiceFactory: ShopifyGraphqlServiceFactory,
  private val monolithService: MonolithService,
  private val shopTokens: ShopTokenStore,
  private val shopifyHmacVerifierService: ShopifyHmacVerifierService,
) {

  suspend fun handleInstall(call: ApplicationCall) {
    call.refuseFraming()
    val rawShop = call.request.queryParameters.getOrFail("shop")
    val shop = call.shopDomainOrRespondText(rawShop, "shop") ?: return
    withMdcEntries(SHOP_MDC_KEY to shop.normalizedShopifyHost) {
      val state = shopifyOAuthService.signedState(shop)
      call.respondRedirect(shopifyOAuthService.authorizeUrl(shop, state))
    }
  }

  suspend fun handleOAuthCallback(call: ApplicationCall) {
    call.refuseFraming()
    val params = call.request.queryParameters
    val hmac = params.getOrFail("hmac")
    val rawShop = params.getOrFail("shop")
    val shop = call.shopDomainOrRespondText(rawShop, "shop") ?: return
    withMdcEntries(SHOP_MDC_KEY to shop.normalizedShopifyHost) {
      val state = params.getOrFail("state")
      val code = params.getOrFail("code")

      if (!shopifyHmacVerifierService.verifySignedQuery(params, hmac)) {
        return@withMdcEntries call.respondTextError(DssError.InvalidSignature("Invalid HMAC"))
      }
      if (!shopifyOAuthService.isSignedStateValid(state, shop)) {
        return@withMdcEntries call.respondTextError(DssError.InvalidSignature("Invalid or expired state"))
      }

      val grant = when (val exchanged = shopifyOAuthService.exchangeCode(shop, code)) {
        is Success -> exchanged.value
        is Failure -> {
          log.warn { "OAuth code exchange failed: ${exchanged.reason.message}" }
          return@withMdcEntries call.respondTextError(exchanged.reason.toDssError())
        }
      }

      // Remembered under the shop Shopify redirected for, so the factory can hand out a service right away.
      // The workflow remembers it again under the canonical domain once it has asked Shopify.
      // An install held for a retailer it drops again: until a store holds the token, the cache does not.
      shopTokens.remember(shop, grant.token, grant.expiry?.expiresAt)
      val shopify = (shopifyGraphqlServiceFactory.forShop(shop) as? ShopLookup.Found)?.value
        ?: return@withMdcEntries call.respondTextError(DssError.UpstreamFailure("could not build a Shopify service for $shop"))

      val report = installShop(
        shopify = shopify,
        monolith = monolithService,
        tokens = shopTokens,
        token = grant.token,
        grantedScopeHandles = grant.scopeHandles,
        webhookCallbackUrl = "$dssBaseUrl${Paths.webhooksShopify}",
        tokenExpiry = grant.expiry,
        holdAsPendingInstallation = !appCustom,
      )
      call.response.header(HttpHeaders.CacheControl, "no-store, no-cache, must-revalidate")
      // The page's URL carries the OAuth code, HMAC and state, and the page loads fonts and links to the portal.
      call.response.header(REFERRER_POLICY_HEADER, "no-referrer")
      // The public app's install goes on to its own page in the shop's admin once the monolith holds it, never before,
      // as Shopify asks of an app after the grant: that page links the merchant to DropNext to claim the install.
      if (!appCustom && report.monolithPersist == MonolithPersistOutcome.HeldForClaim) {
        return@withMdcEntries call.respondRedirect(report.shop.adminAppUrl(appClientId))
      }
      val page = renderOAuthInstallPage(report, portalUrl, currentTraceId(), appStoreInstall = !appCustom)
      call.respondText(page, ContentType.Text.Html, HttpStatusCode.OK)
    }
  }
}

/**
 * Neither route is ever framed: both are opened at the top level, the callback's answer is a page, and Shopify asks
 * for `frame-ancestors` on every route that renders HTML. Set first, so that a refusal carries it too.
 */
private fun ApplicationCall.refuseFraming() {
  response.header(CONTENT_SECURITY_POLICY_HEADER, "frame-ancestors 'none'")
}
