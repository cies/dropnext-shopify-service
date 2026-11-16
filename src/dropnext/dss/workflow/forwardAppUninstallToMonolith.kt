package dropnext.dss.workflow

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import dropnext.dss.contract.StoreUninstallRequest
import dropnext.dss.domain.ShopDomain
import dropnext.dss.domain.ShopifyShopRef
import dropnext.dss.domain.ShopifyWebhookRef
import dropnext.dss.lib.monolith.MonolithService
import dropnext.dss.lib.monolith.logMonolithFailure
import dropnext.dss.lib.shopify.graphql.ShopifyError
import dropnext.dss.lib.shopify.graphql.ShopifyGraphqlServiceFactory
import dropnext.dss.lib.shopify.token.ShopLookup
import dropnext.dss.lib.shopify.token.ShopTokenStore
import java.time.Instant


/** What forwarding an uninstall came to, and whether the monolith disconnected the store (null when it was not told or did not answer). */
data class AppUninstallForward(val outcome: WebhookMirrorOutcome, val disconnected: Boolean?)

/**
 * Tells the monolith that the app was uninstalled from [shop], which disconnects its store, once Shopify confirms it.
 *
 * The HMAC signs the body alone, and an uninstall's body is the same for every uninstall of a shop,
 * so a captured delivery re-sent with fresh headers would disconnect a store that was installed again since.
 * Shopify itself is the witness: the shop's current token, read from the monolith, is refused after a real uninstall.
 * Only that refusal, or a monolith that holds no token, lets the uninstall through.
 * A token Shopify still accepts makes the delivery stale or replayed: it is skipped, and Shopify gets a `200`.
 * A token that cannot be read or a probe that fails otherwise is a failure like any mirror's,
 * which Shopify redelivers when a retry can help.
 *
 * Once told, any answer of the monolith is the end of it, a store that was disconnected already included.
 * [uninstalledAt] is when Shopify says it happened, which the monolith holds against the store's current token.
 */
suspend fun forwardAppUninstallToMonolith(
  shopTokens: ShopTokenStore,
  shopifyServices: ShopifyGraphqlServiceFactory,
  monolith: MonolithService,
  shop: ShopDomain,
  shopRef: ShopifyShopRef?,
  uninstalledAt: Instant,
  webhookRef: ShopifyWebhookRef,
): AppUninstallForward {
  // A cached token may be one a reinstall has replaced at the monolith, and Shopify refuses that one too:
  // forgetting it first makes the probe ask the monolith for the shop's current token.
  shopTokens.forgetAll(shop)
  when (val lookup = shopifyServices.forShop(shop)) {
    is ShopLookup.Found -> when (val probe = lookup.value.shopIdentity()) {
      is Success -> return notForwarded(WebhookMirrorOutcome.Skipped(WebhookSkipReason.UNINSTALL_NOT_CONFIRMED))
      is Failure -> if (probe.reason !is ShopifyError.TokenRejected) {
        return notForwarded(WebhookMirrorOutcome.ShopifyFailed(probe.reason))
      }
    }
    // Nothing to probe with; the monolith's own handling of an uninstall is idempotent.
    ShopLookup.Missing -> Unit
    ShopLookup.Unavailable -> return notForwarded(WebhookMirrorOutcome.TokenUnavailable)
  }

  val request = StoreUninstallRequest(
    shopifySubdomain = shop.subdomainOnly,
    uninstalledAt = uninstalledAt.toString(),
    shopifyWebhookRef = webhookRef.value,
    shopifyShopRef = shopRef?.value,
  )
  val answer = try {
    monolith.postStoreUninstall(request)
  } finally {
    // A lookup that ran meanwhile may have cached the dead token again, before the monolith dropped it.
    shopTokens.forgetAll(shop)
  }
  return when (answer) {
    is Success -> AppUninstallForward(WebhookMirrorOutcome.Mirrored, disconnected = answer.value.disconnected)
    is Failure -> {
      logMonolithFailure("postStoreUninstall", answer.reason)
      notForwarded(WebhookMirrorOutcome.MonolithFailed(answer.reason))
    }
  }
}

private fun notForwarded(outcome: WebhookMirrorOutcome) = AppUninstallForward(outcome, disconnected = null)
