package dropnext.dss.workflow

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import dropnext.dss.domain.EmbeddedAppState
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
 * else a store of the monolith whose token resolves and whose grant lacks no scope is connected; else the page starts
 * OAuth, for the first install and every reinstall. Whatever could not be asked is [EmbeddedAppState.Unavailable], as a
 * guess would send a connected shop through OAuth, or leave a broken one looking connected.
 *
 * The OAuth callback caches the token of every install it hands the monolith, and only the monolith knows whether a
 * store holds it. So the pending installation comes first: the monolith deletes it when a store takes it over, and one
 * that is there is a token no store holds, even for a shop that has a store (a reinstall, a re-authorization), which the
 * cached token would otherwise make look connected. For the same reason a store is asked of the monolith, never of the
 * cache alone.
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
  if (store?.apiKey != null) {
    connectedState(shop, shopifyServices, webhookCallbackUrl)?.let { return it }
  }
  return EmbeddedAppState.StartOAuth
}

/** Connected, or unavailable; null when the token or the grant is not good enough, which takes OAuth. */
private suspend fun connectedState(
  shop: ShopDomain,
  shopifyServices: ShopifyGraphqlServiceFactory,
  webhookCallbackUrl: String,
): EmbeddedAppState? {
  val shopify: ShopifyGraphqlService = when (val lookup = shopifyServices.forShop(shop)) {
    is ShopLookup.Found -> lookup.value
    ShopLookup.Missing -> return null
    ShopLookup.Unavailable -> return EmbeddedAppState.Unavailable
  }
  val accessScopes = when (val listed = shopify.accessScopeHandles()) {
    is Success -> ShopifyAccessScopeReport.from(listed.value)
    is Failure -> {
      val reason = listed.reason
      if (reason is ShopifyError.TokenRejected) return null
      log.warn { "Embedded page: the access scopes query failed error=${reason.message}" }
      return EmbeddedAppState.Unavailable
    }
  }
  if (!accessScopes.isComplete) return null
  val webhooks = when (val scanned = scanShopifyWebhooks(shopify, webhookCallbackUrl)) {
    is Success -> scanned.value
    is Failure -> {
      log.warn { "Embedded page: the webhook subscriptions query failed error=${scanned.reason.message}" }
      null
    }
  }
  return EmbeddedAppState.Connected(accessScopes, webhooks)
}
