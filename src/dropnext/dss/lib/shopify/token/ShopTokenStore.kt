package dropnext.dss.lib.shopify.token

import dropnext.dss.domain.ShopDomain
import dropnext.dss.domain.ShopifyAdminToken
import java.time.Instant


/**
 * Where a shop's Admin token comes from and goes to.
 *
 * The one place that hands out tokens, so the OAuth callback, the monolith's `PUT /stores/api-key`
 * and the Graphql service factory all agree on what "the token for this shop" is.
 */
interface ShopTokenStore {
  /**
   * The shop's token. One with less than [SHOP_TOKEN_REFRESH_MARGIN] left is a miss, asked of the source of truth, which
   * refreshes it; what that answers is handed out for this call even when it is inside the margin, but never once it has
   * expired. Shopify would refuse that one as if it were revoked, which costs a webhook its delivery, so it counts as no
   * answer ([ShopLookup.Unavailable]) and the delivery is retried.
   */
  suspend fun resolve(shop: ShopDomain): ShopLookup<ShopifyAdminToken>

  /** [expiresAt] is null for a non-expiring token. */
  fun remember(shop: ShopDomain, token: ShopifyAdminToken, expiresAt: Instant? = null)

  /** When the token held for [shop] expires: null for a non-expiring token, and for none. Never asks the source of truth. */
  fun expiresAt(shop: ShopDomain): Instant?

  /**
   * Drops the [token] Shopify rejected for [shop], so the next [resolve] asks the source of truth again: the monolith
   * may hold a newer one from a reinstall this instance never saw, and without this the stale token would be retried
   * until a restart.
   *
   * The token is a parameter because only that one may go. A request that started out with the old token can get its
   * `401` after a newer one was remembered (a reinstall's OAuth callback, a `PUT /stores/api-key`), and evicting by shop
   * alone would throw the working token away together with the dead one.
   */
  fun forget(shop: ShopDomain, token: ShopifyAdminToken)

  /**
   * Drops every token of [shop]: the app was uninstalled, so Shopify has revoked them all. A stale uninstall (delivered
   * after a reinstall) throws the new token away too, which costs one re-read from the monolith: this is only a cache.
   */
  fun forgetAll(shop: ShopDomain)
}
