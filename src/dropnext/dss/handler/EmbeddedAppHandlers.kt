package dropnext.dss.handler

import dropnext.dss.lib.crypto.SHOP_LINK_TOKEN_LIFETIME
import dropnext.dss.lib.crypto.cspScriptHash
import dropnext.dss.lib.crypto.signShopLinkToken
import dropnext.dss.lib.ktor.DssError
import dropnext.dss.lib.ktor.respondTextError
import dropnext.dss.lib.monolith.MonolithService
import dropnext.dss.lib.shopify.graphql.ShopifyGraphqlServiceFactory
import dropnext.dss.lib.shopify.idtoken.IdTokenVerification
import dropnext.dss.lib.shopify.idtoken.verifyShopifyIdToken
import dropnext.dss.lib.shopify.oauth.OAuthError
import dropnext.dss.lib.shopify.oauth.ShopifyOAuthService
import dropnext.dss.lib.shopify.oauth.adminAppUrl
import dropnext.dss.lib.shopify.token.ShopTokenStore
import dropnext.dss.lib.shopify.webhook.ShopifyHmacVerifierService
import dropnext.dss.lib.slf4j.SHOP_MDC_KEY
import dropnext.dss.lib.slf4j.currentTraceId
import dropnext.dss.lib.slf4j.withMdcEntries
import dropnext.dss.domain.EmbeddedAppState
import dropnext.dss.domain.MonolithPersistOutcome
import dropnext.dss.domain.ShopifyAppSecret
import dropnext.dss.domain.ShopDomain
import dropnext.dss.domain.ShopifyShopLinkKey
import dropnext.dss.path.Paths
import dropnext.dss.presentation.APP_BRIDGE_SCRIPT_URL
import dropnext.dss.presentation.embeddedAppInstallScript
import dropnext.dss.presentation.renderEmbeddedAppPage
import dropnext.dss.workflow.ShopInstallLocks
import dropnext.dss.workflow.TokenExchangeOutcome
import dropnext.dss.workflow.embeddedAppStateOf
import dropnext.dss.workflow.installShopByTokenExchange
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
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
 * signed query, which is the only proof of the shop: no cookie, nothing the browser sends back. For a shop without a
 * usable token the page posts an ID token App Bridge issued to `POST /app/install`, which is how the public app gets
 * its tokens: Shopify installs it itself (managed installation) and never calls an OAuth callback.
 * Beside them, the way into the app from outside the admin (`/admin-app`).
 */
class EmbeddedAppHandlers(
  /** Null for the custom app (`SHOPIFY_APP_CUSTOM`), which has none of these routes. */
  private val storeFormLink: StoreFormLink?,
  private val appClientId: String,
  /** What App Bridge signs an ID token with. */
  private val appClientSecret: ShopifyAppSecret,
  private val shopifyOAuthService: ShopifyOAuthService,
  private val shopTokens: ShopTokenStore,
  private val dssBaseUrl: String,
  /** Where the page links a connected shop to: the retailer portal's root. */
  private val portalUrl: String,
  private val monolithService: MonolithService,
  private val shopifyGraphqlServiceFactory: ShopifyGraphqlServiceFactory,
  private val shopifyHmacVerifierService: ShopifyHmacVerifierService,
  private val clock: Clock,
) {
  private val webhookCallbackUrl = "$dssBaseUrl${Paths.webhooksShopify}"
  private val installLocks = ShopInstallLocks()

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
      call.response.header(CONTENT_SECURITY_POLICY_HEADER, contentSecurityPolicy(shop, state))
      val storeFormUrl = storeFormLink.forShop(shop)
      val traceId = currentTraceId()
      val page = renderEmbeddedAppPage(state, shop, appClientId, portalUrl, Paths.appInstall, storeFormUrl, traceId)
      val status = if (state == EmbeddedAppState.Unavailable) HttpStatusCode.ServiceUnavailable else HttpStatusCode.OK
      call.respondText(page, ContentType.Text.Html, status)
    }
  }

  /**
   * `POST /app/install`: the page's script posts the ID token App Bridge issued, as `Authorization: Bearer`, and this
   * exchanges it for the shop's token ([installShopByTokenExchange], which decides again whether one is needed).
   * The ID token is the only proof of the shop; the request names no other. A refusal says nothing of why: the reason is
   * in the log line. The answer is `{"state": …}`, which the script reads: `awaiting_claim` or `connected` reload the
   * page, `grant_incomplete` is a store that took the new token but still lacks a scope Shopify has not granted.
   */
  suspend fun handleInstall(call: ApplicationCall) {
    if (storeFormLink == null) return call.respondTextError(DssError.NotFound("not found"))
    call.response.header(HttpHeaders.CacheControl, "no-store")
    val idToken = call.bearerToken() ?: run {
      log.warn { "Embedded install refused: no bearer ID token" }
      return call.respondTextError(DssError.UnverifiedEmbeddedRequest(REOPEN_THE_APP))
    }
    val shop = when (val verified = verifyShopifyIdToken(idToken, appClientId, appClientSecret, clock.instant())) {
      is IdTokenVerification.Verified -> verified.shop
      is IdTokenVerification.Refused -> {
        log.warn { "Embedded install refused: the ID token did not verify reason=${verified.reason.name.lowercase()}" }
        return call.respondTextError(DssError.UnverifiedEmbeddedRequest(REOPEN_THE_APP))
      }
    }
    withMdcEntries(SHOP_MDC_KEY to shop.normalizedShopifyHost) {
      val outcome = installShopByTokenExchange(
        shop,
        idToken,
        shopifyOAuthService,
        monolithService,
        shopifyGraphqlServiceFactory,
        shopTokens,
        webhookCallbackUrl,
        installLocks,
      )
      when (outcome) {
        is TokenExchangeOutcome.NotExchanged -> when (val state = outcome.state) {
          EmbeddedAppState.AwaitingClaim -> call.respondInstallState("awaiting_claim")
          is EmbeddedAppState.Connected -> call.respondInstallState("connected")
          EmbeddedAppState.Unavailable ->
            call.respondText("DropNext cannot be reached right now.", status = HttpStatusCode.ServiceUnavailable)
          is EmbeddedAppState.Install -> error("an install answered that it needs one: ${state.reason}")
        }
        is TokenExchangeOutcome.ExchangeFailed -> when (outcome.error) {
          is OAuthError.IdTokenRejected -> call.respondTextError(DssError.UnverifiedEmbeddedRequest(REOPEN_THE_APP))
          else -> call.respondTextError(DssError.UpstreamFailure("Shopify did not exchange the ID token"))
        }
        is TokenExchangeOutcome.Installed -> {
          val report = outcome.report
          when (report.monolithPersist) {
            MonolithPersistOutcome.HeldForClaim -> call.respondInstallState("awaiting_claim")
            is MonolithPersistOutcome.Persisted ->
              call.respondInstallState(if (report.accessScopes.isComplete) "connected" else "grant_incomplete")
            // Not `Failed.toDssError()`, whose text says the token is cached: a held install's token is not.
            is MonolithPersistOutcome.Failed ->
              call.respondTextError(DssError.UpstreamFailure("DropNext did not take the store's token"))
          }
        }
      }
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
   * every answer. Scripts: App Bridge, and the script that installs, by its hash. The script's `fetch` goes to this
   * page's own origin, which no `connect-src` restricts.
   */
  private fun contentSecurityPolicy(shop: ShopDomain, state: EmbeddedAppState): String {
    val installScript =
      if (state is EmbeddedAppState.Install) " '${cspScriptHash(embeddedAppInstallScript(Paths.appInstall))}'"
      else ""
    return "frame-ancestors https://${shop.normalizedShopifyHost} $SHOPIFY_ADMIN_ORIGIN; " +
      "script-src ${APP_BRIDGE_SCRIPT_URL.substringBeforeLast('/')}/$installScript"
  }
}

private const val REOPEN_THE_APP = "Open the app from your Shopify admin again."

/** The ID token of `Authorization: Bearer <token>`; null without one. */
private fun ApplicationCall.bearerToken(): String? {
  val (scheme, token) = request.headers[HttpHeaders.Authorization]?.trim()?.split(' ', limit = 2)
    ?.takeIf { it.size == 2 } ?: return null
  return token.trim().takeIf { scheme.equals("Bearer", ignoreCase = true) && it.isNotEmpty() }
}

/** The page's script reads `state`; the trace id travels in its header as on every answer. */
private suspend fun ApplicationCall.respondInstallState(state: String) =
  respondText("""{"state":"$state"}""", ContentType.Application.Json)

private fun EmbeddedAppState.logLabel(): String = when (this) {
  is EmbeddedAppState.Connected -> "connected"
  EmbeddedAppState.AwaitingClaim -> "awaiting_claim"
  is EmbeddedAppState.Install -> "install_${reason.name.lowercase()}"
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
