package dropnext.dss.lib.shopify.token

import dropnext.dss.domain.ShopDomain
import dropnext.dss.domain.ShopifyAdminToken
import io.github.oshai.kotlinlogging.KotlinLogging
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock


private val log = KotlinLogging.logger {}

/**
 * In-memory [ShopTokenStore], as the DSS has no database (it is stateless): basically a cache.
 *
 * Filled by the OAuth callback and `PUT /stores/api-key`, and —on a miss— by [fallback], which production wires to a
 * monolith lookup so a restarted instance recovers its tokens. A token with less than [SHOP_TOKEN_REFRESH_MARGIN] left
 * on [clock] is a miss too: the monolith refreshes it, and this service never does.
 *
 * Backed by a [ConcurrentHashMap] so callbacks, webhook handlers and the fallback can write concurrently.
 * Keys are canonical [ShopDomain] values, so case-insensitive lookups are unnecessary.
 */
class InMemoryShopTokenStore(
  initial: Map<ShopDomain, ShopifyAdminToken> = emptyMap(),
  private val clock: Clock = Clock.systemUTC(),
  private val fallback: suspend (ShopDomain) -> ShopLookup<ShopToken> = { ShopLookup.Missing },
) : ShopTokenStore {
  private val tokens: ConcurrentHashMap<ShopDomain, ShopToken> =
    ConcurrentHashMap(initial.mapValues { (_, token) -> ShopToken(token, expiresAt = null) })

  /** One per shop that ever missed: a mutex is a few words, and the set of shops is small. */
  private val lookups = ConcurrentHashMap<ShopDomain, Mutex>()

  override suspend fun resolve(shop: ShopDomain): ShopLookup<ShopifyAdminToken> {
    tokens[shop]?.takeIf { it.isFreshAt(clock.instant()) }?.let { return ShopLookup.Found(it.token) }
    // One lookup per shop at a time: a burst of deliveries for a shop this instance does not know yet (every deploy
    // starts with an empty cache) asks the monolith once, and the rest find the answer cached when their turn comes.
    // A mutex rather than one shared job, so a caller that is cancelled while it waits (a webhook past its budget)
    // takes nothing away from the others.
    return lookups.computeIfAbsent(shop) { Mutex() }.withLock {
      val cached = tokens[shop]
      if (cached != null && cached.isFreshAt(clock.instant())) return ShopLookup.Found(cached.token)
      when (val fetched = fallback(shop)) {
        is ShopLookup.Found -> {
          // The monolith promises a refreshed token or no answer: an expired one is a bug there, or skew between the
          // two clocks, and a retry may find it refreshed.
          if (fetched.value.isExpiredAt(clock.instant())) {
            val detail = "subdomain=${shop.subdomainOnly} expiresAt=${fetched.value.expiresAt}"
            log.warn { "The monolith answered an expired Shopify token: not used $detail" }
            return ShopLookup.Unavailable
          }
          // A `remember` that landed while the fallback was in flight (an OAuth callback, a `PUT /stores/api-key`) is
          // newer than what the monolith answered and must win; a token about to expire that was there before does not.
          val kept = tokens.compute(shop) { _, current -> if (current != null && current !== cached) current else fetched.value }
          ShopLookup.Found(kept!!.token)
        }
        // The monolith holds no token (it may have been refused): one about to expire is not kept either.
        ShopLookup.Missing -> {
          cached?.let { tokens.remove(shop, it) }
          ShopLookup.Missing
        }
        // A monolith that did not answer this request may answer the next one; a token about to expire is not handed out.
        ShopLookup.Unavailable -> ShopLookup.Unavailable
      }
    }
  }

  override fun remember(shop: ShopDomain, token: ShopifyAdminToken, expiresAt: Instant?) {
    tokens[shop] = ShopToken(token, expiresAt)
  }

  override fun expiresAt(shop: ShopDomain): Instant? = tokens[shop]?.expiresAt

  override fun forget(shop: ShopDomain, token: ShopifyAdminToken) {
    tokens.computeIfPresent(shop) { _, current -> current.takeUnless { it.token == token } }
  }

  override fun forgetAll(shop: ShopDomain) {
    tokens.remove(shop)
  }

  /** What is cached right now, without consulting the fallback — for diagnostics and tests. */
  fun cached(shop: ShopDomain): ShopifyAdminToken? = tokens[shop]?.token
}
