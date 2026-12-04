package dropnext.dss.workflow

import dropnext.dss.domain.ShopDomain
import dropnext.dss.domain.ShopifyAdminToken
import dropnext.dss.lib.shopify.token.ShopLookup
import dropnext.dss.lib.shopify.token.ShopToken
import dropnext.dss.testutil.fake.FakeMonolithService
import dropnext.dss.testutil.fixture.ACME_SHOP
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test


/**
 * The token store's fallback, which is how a restarted instance recovers the tokens it held in memory. It must not
 * raise, and it must tell "the monolith has no token" from "the monolith could not be asked": the caller is a webhook
 * handler, which acknowledges the first and asks Shopify to redeliver the second.
 */
class ResolveShopTokenFromMonolithTest {

  @Test
  fun `a store the monolith knows answers its api key`() = runBlocking {
    val monolith = FakeMonolithService().apply { getStoreToken = ShopifyAdminToken("shpat_from_monolith") }
    val expected = ShopToken(ShopifyAdminToken("shpat_from_monolith"), expiresAt = null)
    assert(resolveShopTokenFromMonolith(monolith, ACME_SHOP) == ShopLookup.Found(expected))
  }

  @Test
  fun `an expiring token comes with its expiry`() = runBlocking {
    val expiresAt = Instant.parse("2026-12-03T13:00:00Z")
    val monolith = FakeMonolithService().apply {
      getStoreToken = ShopifyAdminToken("shpat_refreshed")
      getStoreTokenExpiresAt = expiresAt
    }
    val expected = ShopToken(ShopifyAdminToken("shpat_refreshed"), expiresAt)
    assert(resolveShopTokenFromMonolith(monolith, ACME_SHOP) == ShopLookup.Found(expected))
  }

  /** The monolith answers `503` when it could not refresh a token that already expired: asked again later, not missing. */
  @Test
  fun `a monolith that could not refresh an expired token is unavailable rather than missing`() = runBlocking {
    val monolith = FakeMonolithService().apply { getStoreRejectionStatus = 503 }
    assert(resolveShopTokenFromMonolith(monolith, ACME_SHOP) == ShopLookup.Unavailable)
  }

  /** The monolith identifies a store by its subdomain; sending the full host would find nothing. */
  @Test
  fun `the lookup asks by subdomain rather than by the myshopify host`() = runBlocking {
    val monolith = FakeMonolithService()
    resolveShopTokenFromMonolith(monolith, ACME_SHOP)
    assert(monolith.getStoreCalls.single() == "acme")
  }

  @Test
  fun `a store the monolith does not know is missing`() = runBlocking {
    val monolith = FakeMonolithService().apply { getStoreReturnsNotFound = true }
    assert(resolveShopTokenFromMonolith(monolith, ACME_SHOP) == ShopLookup.Missing)
  }

  @Test
  fun `a known store with no api key is missing`() = runBlocking {
    val monolith = FakeMonolithService().apply { getStoreToken = null }
    assert(resolveShopTokenFromMonolith(monolith, ACME_SHOP) == ShopLookup.Missing)
  }

  @Test
  fun `an unreachable monolith is unavailable rather than missing`() = runBlocking {
    val monolith = FakeMonolithService().apply { getStoreTransportFailure = true }
    assert(resolveShopTokenFromMonolith(monolith, ACME_SHOP) == ShopLookup.Unavailable)
  }
}
