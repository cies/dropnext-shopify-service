package dropnext.dss.workflow

import dev.forkhandles.result4k.Failure
import dropnext.dss.domain.ShopifyAdminToken
import dropnext.dss.domain.ShopifyShopRef
import dropnext.dss.domain.ShopifyWebhookRef
import dropnext.dss.lib.monolith.MonolithError
import dropnext.dss.lib.shopify.graphql.ShopifyError
import dropnext.dss.lib.shopify.token.InMemoryShopTokenStore
import dropnext.dss.testutil.fake.FakeMonolithService
import dropnext.dss.testutil.fake.FakeShopifyGraphqlService
import dropnext.dss.testutil.fake.FakeShopifyGraphqlServiceFactory
import dropnext.dss.testutil.fixture.ACME_SHOP
import dropnext.dss.testutil.fixture.OTHER_SHOP
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test


private val uninstalledAt = Instant.parse("2026-11-13T09:30:00Z")

private val webhookRef = ShopifyWebhookRef("wh-uninstall")

private val revoked = ShopifyError.TokenRejected(401)


/**
 * The uninstall is forwarded only when Shopify confirms it by refusing the shop's current token, or when there is no
 * token to ask with. The store's fallback is the monolith, as in production, so a case can tell a token read from the
 * monolith from one that was only cached.
 */
class ForwardAppUninstallToMonolithTest {

  private val monolith = FakeMonolithService()
  private val shopify = FakeShopifyGraphqlService(ACME_SHOP)
  private val tokens = InMemoryShopTokenStore(
    mapOf(ACME_SHOP to ShopifyAdminToken("shpat_cached"), OTHER_SHOP to ShopifyAdminToken("shpat_other")),
    fallback = { shop -> resolveShopTokenFromMonolith(monolith, shop) },
  )

  private suspend fun forward(
    factory: FakeShopifyGraphqlServiceFactory = FakeShopifyGraphqlServiceFactory(shopify, tokens),
  ): AppUninstallForward =
    forwardAppUninstallToMonolith(tokens, factory, monolith, ACME_SHOP, ShopifyShopRef(548380009L), uninstalledAt, webhookRef)

  @Test
  fun `a token Shopify refuses confirms the uninstall, which reaches the monolith`() = runBlocking {
    shopify.shopIdentityResult = Failure(revoked)

    val forward = forward()

    assert(forward == AppUninstallForward(WebhookMirrorOutcome.Mirrored, disconnected = true))
    val request = monolith.postStoreUninstallCalls.single()
    assert(request.shopifySubdomain == "acme")
    assert(request.shopifyShopRef == 548380009L)
    assert(request.uninstalledAt == "2026-11-13T09:30:00Z")
    assert(request.shopifyWebhookRef == "wh-uninstall")
    assert(tokens.cached(ACME_SHOP) == null)
    assert(tokens.cached(OTHER_SHOP) == ShopifyAdminToken("shpat_other"))
  }

  /** A cached token can be one a reinstall replaced; Shopify refuses it too, which must not pass for an uninstall. */
  @Test
  fun `the probe asks the monolith for the shop's token rather than the cache`() = runBlocking {
    shopify.shopIdentityResult = Failure(revoked)

    forward()

    assert(monolith.getStoreCalls == listOf("acme"))
    assert(shopify.shopIdentityCalls.size == 1)
  }

  /** The signature covers the body alone, and every uninstall of a shop has the same body: this is what a replay looks like. */
  @Test
  fun `a token Shopify still accepts leaves the store connected`() = runBlocking {
    val forward = forward()

    assert(forward == AppUninstallForward(WebhookMirrorOutcome.Skipped(WebhookSkipReason.UNINSTALL_NOT_CONFIRMED), null))
    assert(!forward.outcome.isTransient)
    assert(monolith.postStoreUninstallCalls.isEmpty())
    // The working token is the monolith's, and the cache holds it again.
    assert(tokens.cached(ACME_SHOP) == ShopifyAdminToken("shpat_fake"))
  }

  @Test
  fun `a shop the monolith holds no token for is forwarded without a probe`() = runBlocking {
    monolith.getStoreToken = null

    val forward = forward()

    assert(forward.outcome == WebhookMirrorOutcome.Mirrored)
    assert(monolith.postStoreUninstallCalls.size == 1)
    assert(shopify.shopIdentityCalls.isEmpty())
  }

  @Test
  fun `a token the monolith could not be asked for is a transient failure, not forwarded`() = runBlocking {
    monolith.getStoreTransportFailure = true

    val forward = forward()

    assert(forward == AppUninstallForward(WebhookMirrorOutcome.TokenUnavailable, disconnected = null))
    assert(forward.outcome.isTransient)
    assert(monolith.postStoreUninstallCalls.isEmpty())
  }

  @Test
  fun `a probe Shopify did not answer is a transient failure, not forwarded`() = runBlocking {
    val down = ShopifyError.Network("connection reset")
    shopify.shopIdentityResult = Failure(down)

    val forward = forward()

    assert(forward == AppUninstallForward(WebhookMirrorOutcome.ShopifyFailed(down), disconnected = null))
    assert(forward.outcome.isTransient)
    assert(monolith.postStoreUninstallCalls.isEmpty())
  }

  /** A frozen shop's token is not a revoked one: nothing confirms the uninstall, and a redelivery reads the same. */
  @Test
  fun `a probe Shopify refuses for another reason is a permanent failure, not forwarded`() = runBlocking {
    val frozen = ShopifyError.HttpError(402)
    shopify.shopIdentityResult = Failure(frozen)

    val forward = forward()

    assert(forward.outcome == WebhookMirrorOutcome.ShopifyFailed(frozen))
    assert(!forward.outcome.isTransient)
    assert(monolith.postStoreUninstallCalls.isEmpty())
  }

  @Test
  fun `a token cached again while the monolith disconnects the store is forgotten once it answered`() = runBlocking {
    shopify.shopIdentityResult = Failure(revoked)
    monolith.postStoreUninstallMeanwhile = { tokens.remember(ACME_SHOP, ShopifyAdminToken("shpat_dead")) }

    forward()

    assert(tokens.cached(ACME_SHOP) == null)
  }

  @Test
  fun `a monolith that fails the forward is a failure, and the tokens stay forgotten`() = runBlocking {
    shopify.shopIdentityResult = Failure(revoked)
    monolith.postStoreUninstallStatus = 503
    monolith.postStoreUninstallMeanwhile = { tokens.remember(ACME_SHOP, ShopifyAdminToken("shpat_dead")) }

    val forward = forward()

    val error = (forward.outcome as WebhookMirrorOutcome.MonolithFailed).error
    assert((error as MonolithError.Rejected).status == 503)
    assert(forward.outcome.isTransient)
    assert(forward.disconnected == null)
    assert(tokens.cached(ACME_SHOP) == null)
  }

  /** The monolith refused what we sent; a redelivery would be refused the same way, so Shopify gets a `200`. */
  @Test
  fun `a monolith 409 on the forward is a permanent failure`() = runBlocking {
    shopify.shopIdentityResult = Failure(revoked)
    monolith.postStoreUninstallStatus = 409

    val forward = forward()

    assert(forward.outcome is WebhookMirrorOutcome.MonolithFailed)
    assert(!forward.outcome.isTransient)
  }
}
