package dropnext.dss.workflow

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import dropnext.dss.domain.EmbeddedAppState
import dropnext.dss.domain.InstallReason
import dropnext.dss.domain.ShopDomain
import dropnext.dss.domain.ShopifyAccessScopeReport
import dropnext.dss.lib.monolith.MonolithService
import dropnext.dss.lib.monolith.logMonolithFailure
import dropnext.dss.lib.shopify.graphql.ShopifyError
import dropnext.dss.lib.shopify.graphql.ShopifyGraphqlService
import dropnext.dss.lib.shopify.graphql.ShopifyGraphqlServiceFactory
import dropnext.dss.lib.shopify.token.ShopLookup
import io.github.oshai.kotlinlogging.KotlinLogging


private val log = KotlinLogging.logger {}

/**
 * What the embedded page says for [shop], asked in this order: a pending installation in the monolith awaits its claim;
 * else a store of the monolith whose token resolves and whose grant lacks no scope is connected; else the shop needs a
 * token exchange, for the first install and every reinstall, with the reason it does. Whatever could not be asked is
 * [EmbeddedAppState.Unavailable], as a guess would exchange a connected shop's working token away, or leave a broken
 * one looking connected. `POST /app/install` asks again before it exchanges anything, for the same reason.
 *
 * The pending installation comes first: the monolith deletes it when a store takes it over, so one that is there is a
 * token no store holds, even for a shop that has a store (a reinstall, a re-authorization), whose store's token may
 * still resolve and would otherwise make it look connected. A store is asked of the monolith, never of the cache alone.
 */
suspend fun embeddedAppStateOf(
  shop: ShopDomain,
  monolith: MonolithService,
  shopifyServices: ShopifyGraphqlServiceFactory,
  webhookCallbackUrl: String,
): EmbeddedAppState {
  when (val pending = monolith.getPendingInstallation(shop.subdomainOnly)) {
    is Success -> if (pending.value != null) return EmbeddedAppState.AwaitingClaim
    is Failure -> {
      logMonolithFailure("getPendingInstallation", pending.reason)
      return EmbeddedAppState.Unavailable
    }
  }
  val store = when (val looked = monolith.getStore(shop.subdomainOnly)) {
    is Success -> looked.value
    is Failure -> {
      logMonolithFailure("getStore", looked.reason)
      return EmbeddedAppState.Unavailable
    }
  }
  if (store == null) return EmbeddedAppState.Install(InstallReason.NO_STORE)
  if (store.apiKey == null) return EmbeddedAppState.Install(InstallReason.NO_TOKEN)
  return storeState(shop, shopifyServices, webhookCallbackUrl)
}

/** A store's state, from what Shopify makes of its token: connected, unavailable, or the reason it needs an exchange. */
private suspend fun storeState(
  shop: ShopDomain,
  shopifyServices: ShopifyGraphqlServiceFactory,
  webhookCallbackUrl: String,
): EmbeddedAppState {
  val shopify: ShopifyGraphqlService = when (val lookup = shopifyServices.forShop(shop)) {
    is ShopLookup.Found -> lookup.value
    ShopLookup.Missing -> return EmbeddedAppState.Install(InstallReason.NO_TOKEN)
    ShopLookup.Unavailable -> return EmbeddedAppState.Unavailable
  }
  val accessScopes = when (val listed = shopify.accessScopeHandles()) {
    is Success -> ShopifyAccessScopeReport.from(listed.value)
    is Failure -> {
      val reason = listed.reason
      if (reason.refusesTheToken()) {
        log.info { "Embedded page: Shopify refuses the store's token error=${reason.message}" }
        return EmbeddedAppState.Install(InstallReason.TOKEN_REFUSED)
      }
      log.warn { "Embedded page: the access scopes query failed error=${reason.message}" }
      return EmbeddedAppState.Unavailable
    }
  }
  if (!accessScopes.isComplete) return EmbeddedAppState.Install(InstallReason.GRANT_INCOMPLETE)
  val webhooks = when (val scanned = scanShopifyWebhooks(shopify, webhookCallbackUrl)) {
    is Success -> scanned.value
    is Failure -> {
      log.warn { "Embedded page: the webhook subscriptions query failed error=${scanned.reason.message}" }
      null
    }
  }
  return EmbeddedAppState.Connected(accessScopes, webhooks)
}

/**
 * Shopify's answer that the token will not do, whatever the shop's state: a `401`, or a `403` for the whole request,
 * as a store installed through another app gets. Anything else (throttling, Shopify down) says nothing about the token,
 * and an exchange on it would retire a token that may well work.
 */
private fun ShopifyError.refusesTheToken(): Boolean =
  this is ShopifyError.TokenRejected || (this is ShopifyError.HttpError && httpStatus == HTTP_FORBIDDEN)

private const val HTTP_FORBIDDEN = 403
