package dropnext.dss.lib.shopify.token

import dropnext.dss.domain.ShopifyAdminToken
import java.time.Duration
import java.time.Instant


/**
 * How long before its expiry a cached token counts as a miss, so a call to Shopify never starts with a token about to
 * expire. The monolith refreshes a token with less than this left, every five minutes and in the lookup it answers us.
 */
val SHOP_TOKEN_REFRESH_MARGIN: Duration = Duration.ofMinutes(15)

/** A shop's Admin token and when it expires; [expiresAt] is null for a non-expiring token. */
data class ShopToken(val token: ShopifyAdminToken, val expiresAt: Instant?) {

  /** Whether the token has more than [SHOP_TOKEN_REFRESH_MARGIN] left at [now]; a non-expiring one always has. */
  fun isFreshAt(now: Instant): Boolean = expiresAt == null || expiresAt.minus(SHOP_TOKEN_REFRESH_MARGIN).isAfter(now)

  fun isExpiredAt(now: Instant): Boolean = expiresAt != null && !expiresAt.isAfter(now)
}
