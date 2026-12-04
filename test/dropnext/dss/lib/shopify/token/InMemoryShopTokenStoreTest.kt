package dropnext.dss.lib.shopify.token

import dropnext.dss.domain.ShopDomain
import dropnext.dss.domain.ShopifyAdminToken
import dropnext.dss.testutil.fixture.ACME_SHOP
import dropnext.dss.testutil.fixture.OTHER_SHOP
import dropnext.dss.testutil.helper.awaitUntil
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test


class InMemoryShopTokenStoreTest {

  @Test
  fun `a seeded token resolves without the fallback`() = runBlocking {
    var fallbackCalls = 0
    val store = InMemoryShopTokenStore(mapOf(ACME_SHOP to ShopifyAdminToken("shpat_seed"))) { fallbackCalls++; ShopLookup.Missing }
    assert(store.resolve(ACME_SHOP) == ShopLookup.Found(ShopifyAdminToken("shpat_seed")))
    assert(fallbackCalls == 0)
  }

  @Test
  fun `a miss asks the fallback once and remembers its answer`() = runBlocking {
    var fallbackCalls = 0
    val store = InMemoryShopTokenStore { fallbackCalls++; ShopLookup.Found(ShopToken(ShopifyAdminToken("shpat_from_monolith"), expiresAt = null)) }
    assert(store.resolve(ACME_SHOP) == ShopLookup.Found(ShopifyAdminToken("shpat_from_monolith")))
    assert(store.resolve(ACME_SHOP) == ShopLookup.Found(ShopifyAdminToken("shpat_from_monolith")))
    assert(fallbackCalls == 1)
    assert(store.cached(ACME_SHOP) == ShopifyAdminToken("shpat_from_monolith"))
  }

  @Test
  fun `a fallback that knows nothing leaves the store empty`() = runBlocking {
    val store = InMemoryShopTokenStore()
    assert(store.resolve(OTHER_SHOP) == ShopLookup.Missing)
    assert(store.cached(OTHER_SHOP) == null)
  }

  /** A monolith that did not answer this request may answer the next one, so nothing is cached and it is asked again. */
  @Test
  fun `an unavailable fallback is passed on and asked again on the next resolve`() = runBlocking {
    var fallbackCalls = 0
    val store = InMemoryShopTokenStore { fallbackCalls++; ShopLookup.Unavailable }
    assert(store.resolve(ACME_SHOP) == ShopLookup.Unavailable)
    assert(store.resolve(ACME_SHOP) == ShopLookup.Unavailable)
    assert(fallbackCalls == 2)
  }

  /** Every deploy starts with an empty cache, and a burst of deliveries for one shop must not become a burst of monolith calls. */
  @Test
  fun `concurrent misses for one shop ask the fallback once`() = runBlocking {
    val fallbackCalls = AtomicInteger()
    val answer = CompletableDeferred<Unit>()
    val store = InMemoryShopTokenStore {
      fallbackCalls.incrementAndGet()
      answer.await()
      ShopLookup.Found(ShopToken(ShopifyAdminToken("shpat_once"), expiresAt = null))
    }

    val lookups = List(10) { async { store.resolve(ACME_SHOP) } }
    assert(awaitUntil { fallbackCalls.get() > 0 })
    answer.complete(Unit)

    assert(lookups.awaitAll().all { it == ShopLookup.Found(ShopifyAdminToken("shpat_once")) })
    assert(fallbackCalls.get() == 1)
  }

  /** A webhook that gives up on its wait, its budget having run out, must not take the lookup down with it. */
  @Test
  fun `a waiter cancelled during another caller's lookup takes nothing away from it`() = runBlocking {
    val started = CompletableDeferred<Unit>()
    val answer = CompletableDeferred<Unit>()
    val store = InMemoryShopTokenStore {
      started.complete(Unit)
      answer.await()
      ShopLookup.Found(ShopToken(ShopifyAdminToken("shpat_once"), expiresAt = null))
    }

    val first = async { store.resolve(ACME_SHOP) }
    started.await()
    val second = async { store.resolve(ACME_SHOP) }
    yield() // The second is now queued behind the first's lookup.
    second.cancel()
    answer.complete(Unit)

    assert(first.await() == ShopLookup.Found(ShopifyAdminToken("shpat_once")))
    assert(second.isCancelled)
    assert(store.cached(ACME_SHOP) == ShopifyAdminToken("shpat_once"))
  }

  @Test
  fun `remember overrides what was seeded`() = runBlocking {
    val store = InMemoryShopTokenStore(mapOf(ACME_SHOP to ShopifyAdminToken("shpat_old")))
    store.remember(ACME_SHOP, ShopifyAdminToken("shpat_new"))
    assert(store.resolve(ACME_SHOP) == ShopLookup.Found(ShopifyAdminToken("shpat_new")))
  }

  @Test
  fun `forget drops the rejected token so the next resolve asks the fallback again`() = runBlocking {
    var fallbackCalls = 0
    val store = InMemoryShopTokenStore(mapOf(ACME_SHOP to ShopifyAdminToken("shpat_stale"))) {
      fallbackCalls++
      ShopLookup.Found(ShopToken(ShopifyAdminToken("shpat_fresh"), expiresAt = null))
    }

    store.forget(ACME_SHOP, ShopifyAdminToken("shpat_stale"))

    assert(store.cached(ACME_SHOP) == null)
    assert(store.resolve(ACME_SHOP) == ShopLookup.Found(ShopifyAdminToken("shpat_fresh")))
    assert(fallbackCalls == 1)
  }

  /** An uninstall revokes every token of the shop: none may stay, whichever it is. */
  @Test
  fun `forgetAll drops every token of the shop and none of another shop's`() {
    val other = ShopDomain.parse("other.myshopify.com")!!
    val store = InMemoryShopTokenStore(
      mapOf(ACME_SHOP to ShopifyAdminToken("shpat_any"), other to ShopifyAdminToken("shpat_other")),
    )

    store.forgetAll(ACME_SHOP)

    assert(store.cached(ACME_SHOP) == null)
    assert(store.cached(other) == ShopifyAdminToken("shpat_other"))
  }

  /** The `401` of a request that started out with the old token arrives after a reinstall remembered a new one. */
  @Test
  fun `forget leaves a token that is not the rejected one`() {
    val store = InMemoryShopTokenStore(mapOf(ACME_SHOP to ShopifyAdminToken("shpat_after_reinstall")))

    store.forget(ACME_SHOP, ShopifyAdminToken("shpat_revoked"))

    assert(store.cached(ACME_SHOP) == ShopifyAdminToken("shpat_after_reinstall"))
  }

  /** An OAuth callback that lands while the monolith lookup is in flight holds the newer token. */
  @Test
  fun `a token remembered during the fallback is not overwritten by the fallback's answer`() = runBlocking {
    lateinit var store: InMemoryShopTokenStore
    store = InMemoryShopTokenStore {
      store.remember(ACME_SHOP, ShopifyAdminToken("shpat_from_reinstall"))
      ShopLookup.Found(ShopToken(ShopifyAdminToken("shpat_from_monolith"), expiresAt = null))
    }

    assert(store.resolve(ACME_SHOP) == ShopLookup.Found(ShopifyAdminToken("shpat_from_reinstall")))
    assert(store.cached(ACME_SHOP) == ShopifyAdminToken("shpat_from_reinstall"))
  }

  @Test
  fun `a token never prints itself`() {
    assert(ShopifyAdminToken("shpat_secret").toString() == "***")
    assert("shpat_secret" !in "token=${ShopifyAdminToken("shpat_secret")}")
  }

  // ---------- expiring tokens ----------

  private val now = Instant.parse("2026-12-03T12:00:00Z")
  private val clock = Clock.fixed(now, ZoneOffset.UTC)

  @Test
  fun `a token with more than the margin left is handed out without asking the fallback`() = runBlocking {
    var fallbackCalls = 0
    val store = InMemoryShopTokenStore(clock = clock) { fallbackCalls++; ShopLookup.Missing }
    store.remember(ACME_SHOP, ShopifyAdminToken("shpat_fresh"), now.plus(Duration.ofMinutes(16)))

    assert(store.resolve(ACME_SHOP) == ShopLookup.Found(ShopifyAdminToken("shpat_fresh")))
    assert(fallbackCalls == 0)
  }

  /** The monolith refreshes a token inside the margin before it answers it; this service never refreshes. */
  @Test
  fun `a token inside the margin is a miss, asked of the fallback, whose answer replaces it`() = runBlocking {
    val refreshedExpiry = now.plus(Duration.ofHours(1))
    var fallbackCalls = 0
    val store = InMemoryShopTokenStore(clock = clock) {
      fallbackCalls++
      ShopLookup.Found(ShopToken(ShopifyAdminToken("shpat_refreshed"), refreshedExpiry))
    }
    store.remember(ACME_SHOP, ShopifyAdminToken("shpat_expiring"), now.plus(Duration.ofMinutes(14)))

    assert(store.resolve(ACME_SHOP) == ShopLookup.Found(ShopifyAdminToken("shpat_refreshed")))
    assert(store.resolve(ACME_SHOP) == ShopLookup.Found(ShopifyAdminToken("shpat_refreshed")))
    assert(fallbackCalls == 1)
    assert(store.expiresAt(ACME_SHOP) == refreshedExpiry)
  }

  @Test
  fun `a token without an expiry is kept`() = runBlocking {
    var fallbackCalls = 0
    val store = InMemoryShopTokenStore(clock = clock) { fallbackCalls++; ShopLookup.Missing }
    store.remember(ACME_SHOP, ShopifyAdminToken("shpat_forever"))

    assert(store.resolve(ACME_SHOP) == ShopLookup.Found(ShopifyAdminToken("shpat_forever")))
    assert(fallbackCalls == 0)
    assert(store.expiresAt(ACME_SHOP) == null)
  }

  /** The monolith answered `503` (a refresh it could not make on an expired token): the old token is not handed out. */
  @Test
  fun `a token inside the margin is not handed out when the fallback cannot be asked`() = runBlocking {
    val store = InMemoryShopTokenStore(clock = clock) { ShopLookup.Unavailable }
    store.remember(ACME_SHOP, ShopifyAdminToken("shpat_expiring"), now.plus(Duration.ofMinutes(5)))

    assert(store.resolve(ACME_SHOP) == ShopLookup.Unavailable)
  }

  /** Shopify refused the refresh token for good, and the monolith cleared the token: nothing is left to use. */
  @Test
  fun `a token inside the margin is dropped when the fallback holds none`() = runBlocking {
    val store = InMemoryShopTokenStore(clock = clock) { ShopLookup.Missing }
    store.remember(ACME_SHOP, ShopifyAdminToken("shpat_expiring"), now.plus(Duration.ofMinutes(5)))

    assert(store.resolve(ACME_SHOP) == ShopLookup.Missing)
    assert(store.cached(ACME_SHOP) == null)
  }

  /** An inline refresh that failed while the token still has minutes left: the monolith answers it, and this call uses it. */
  @Test
  fun `a token inside the margin that the fallback answers is handed out for the call`() = runBlocking {
    val stillValid = now.plus(Duration.ofMinutes(5))
    var fallbackCalls = 0
    val store = InMemoryShopTokenStore(clock = clock) {
      fallbackCalls++
      ShopLookup.Found(ShopToken(ShopifyAdminToken("shpat_expiring"), stillValid))
    }

    assert(store.resolve(ACME_SHOP) == ShopLookup.Found(ShopifyAdminToken("shpat_expiring")))
    assert(store.resolve(ACME_SHOP) == ShopLookup.Found(ShopifyAdminToken("shpat_expiring")))
    // Asked again each time: the monolith's job may have refreshed it meanwhile.
    assert(fallbackCalls == 2)
  }

  /**
   * The monolith promises never to answer an expired token: Shopify would refuse it as if it were revoked, and a webhook
   * would be acknowledged and lost. One it answers all the same (a bug, or skew between the clocks) is no answer.
   */
  @Test
  fun `a token the fallback answers already expired is not handed out, nor cached, and is asked for again`() = runBlocking {
    var fallbackCalls = 0
    val store = InMemoryShopTokenStore(clock = clock) {
      fallbackCalls++
      ShopLookup.Found(ShopToken(ShopifyAdminToken("shpat_expired"), now))
    }

    assert(store.resolve(ACME_SHOP) == ShopLookup.Unavailable)
    assert(store.cached(ACME_SHOP) == null)
    assert(store.resolve(ACME_SHOP) == ShopLookup.Unavailable)
    assert(fallbackCalls == 2)
  }
}
