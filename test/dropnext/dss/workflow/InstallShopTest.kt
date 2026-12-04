package dropnext.dss.workflow

import dropnext.dss.testutil.fixture.testShopIdentity
import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import dropnext.dss.domain.MonolithPersistOutcome
import dropnext.dss.domain.ProductCount
import dropnext.dss.domain.ShopifyAccessScope
import dropnext.dss.domain.ShopifyAdminToken
import dropnext.dss.domain.ShopifyRefreshToken
import dropnext.dss.domain.ShopifyShopRef
import dropnext.dss.domain.StoreId
import dropnext.dss.domain.WebhookTopicStatus
import dropnext.dss.lib.shopify.graphql.ShopIdentityInfo
import dropnext.dss.lib.shopify.graphql.ShopifyError
import dropnext.dss.lib.shopify.oauth.ShopifyTokenExpiry
import dropnext.dss.lib.shopify.token.InMemoryShopTokenStore
import dropnext.dss.lib.shopify.webhook.ShopifyWebhookTopic
import dropnext.dss.testutil.fake.FakeMonolithService
import dropnext.dss.testutil.fake.FakeShopifyGraphqlService
import dropnext.dss.testutil.fixture.ACME_SHOP
import dropnext.dss.testutil.fixture.CANONICAL_ACME_SHOP
import dropnext.dss.testutil.helper.GLOBAL_LOG_REGISTRY
import dropnext.dss.testutil.helper.capturingLogs
import java.time.Instant
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock


private val installedToken = ShopifyAdminToken("shpat_installed")
private const val CALLBACK_URL = "https://dss.test/webhooks/shopify"
private val everyScope = ShopifyAccessScope.entries.map { it.handle }


/**
 * The post-OAuth install, which is defined by what it does when a step fails: the shop has already
 * granted the token, so every failure has to end up on the confirmation page rather than aborting
 * the install and inviting the merchant to try again.
 *
 * The rendering of these reports is covered by `RenderOAuthInstallPageTest`; what is checked here is
 * that the workflow actually produces them.
 */
class InstallShopTest {

  @Test
  fun `a clean install reports the shop id, the product count and the cached token`() = runBlocking {
    val tokens = InMemoryShopTokenStore()
    val monolith = FakeMonolithService().apply { putStoreApiKeyStoreId = 4242L }
    val shopify = FakeShopifyGraphqlService(ACME_SHOP).apply {
      shopIdentityResult = Success(testShopIdentity(shopRef = ShopifyShopRef(9988L), domain = ACME_SHOP))
      productCountResult = Success(ProductCount(count = 3, isExact = true))
    }
    val report = installShop(shopify, monolith, tokens, installedToken, everyScope, CALLBACK_URL)

    assert(report.shop == ACME_SHOP)
    assert(report.shopRef == ShopifyShopRef(9988L))
    assert(report.productCount == ProductCount(count = 3, isExact = true))
    assert(report.monolithPersist == MonolithPersistOutcome.Persisted(StoreId(4242L)))
    assert(tokens.cached(ACME_SHOP) == installedToken)
  }

  /** The monolith is where the token outlives a restart, so what it is sent is the install's other half. */
  @Test
  fun `a clean install persists the granted token and the shop id under the shop's subdomain`() = runBlocking {
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService(ACME_SHOP).apply {
      shopIdentityResult = Success(testShopIdentity(shopRef = ShopifyShopRef(9988L), domain = ACME_SHOP))
    }
    installShop(shopify, monolith, InMemoryShopTokenStore(), installedToken, everyScope, CALLBACK_URL)

    val persisted = monolith.putStoreApiKeyCalls.single()
    assert(persisted.shopifySubdomain == "acme")
    assert(persisted.apiKey == installedToken.value)
    assert(persisted.shopifyShopRef == 9988L)
  }

  /** The grant travels with the token, so the monolith can clear a store's need for re-authorization, or keep it. */
  @Test
  fun `an install persists the scopes it was granted and the ones it lacks`() = runBlocking {
    val monolith = FakeMonolithService()
    val granted = ShopifyAccessScope.entries.drop(1).map { it.handle }
    installShop(FakeShopifyGraphqlService(ACME_SHOP), monolith, InMemoryShopTokenStore(), installedToken, granted, CALLBACK_URL)

    val persisted = monolith.putStoreApiKeyCalls.single()
    assert(persisted.grantedAccessScopes == granted)
    assert(persisted.missingAccessScopes == listOf(ShopifyAccessScope.entries.first().handle))
  }

  /** The monolith keeps the refresh token and refreshes; the DSS caches the token until shortly before it expires. */
  @Test
  fun `an install of an expiring token persists its refresh token and lifetimes, and caches the token with its expiry`() =
    runBlocking {
      val tokens = InMemoryShopTokenStore()
      val monolith = FakeMonolithService()
      val shopify = FakeShopifyGraphqlService(ACME_SHOP).apply {
        shopIdentityResult = Success(testShopIdentity(shopRef = ShopifyShopRef(9988L), domain = ACME_SHOP))
      }
      val expiry = ShopifyTokenExpiry(
        expiresAt = Instant.parse("2026-12-03T13:00:00Z"),
        expiresInSeconds = 3600,
        refreshToken = ShopifyRefreshToken("shprt_installed"),
        refreshTokenExpiresInSeconds = 7776000,
      )

      installShop(shopify, monolith, tokens, installedToken, everyScope, CALLBACK_URL, tokenExpiry = expiry)

      val persisted = monolith.putStoreApiKeyCalls.single()
      assert(persisted.refreshToken == "shprt_installed")
      assert(persisted.expiresIn == 3600L)
      assert(persisted.refreshTokenExpiresIn == 7776000L)
      assert(tokens.expiresAt(ACME_SHOP) == expiry.expiresAt)
    }

  /** An empty list, not `null`: a complete grant is news, and `null` would leave the monolith's flag as it is. */
  @Test
  fun `a complete grant persists an empty list of missing scopes`() = runBlocking {
    val monolith = FakeMonolithService()
    installShop(FakeShopifyGraphqlService(ACME_SHOP), monolith, InMemoryShopTokenStore(), installedToken, everyScope, CALLBACK_URL)

    val persisted = monolith.putStoreApiKeyCalls.single()
    assert(persisted.grantedAccessScopes == everyScope)
    assert(persisted.missingAccessScopes == emptyList<String>())
  }

  /** Without an identity the workflow falls back to the shop the service is bound to. */
  @Test
  fun `a failing identity lookup still caches the token under the bound shop`() = runBlocking {
    val tokens = InMemoryShopTokenStore()
    val shopify = FakeShopifyGraphqlService(ACME_SHOP).apply {
      shopIdentityResult = Failure(ShopifyError.Network("shop identity unreachable"))
    }
    val report = installShop(shopify, FakeMonolithService(), tokens, installedToken, everyScope, CALLBACK_URL)

    assert(report.shopRef == null)
    assert(report.shop == ACME_SHOP)
    assert(tokens.cached(ACME_SHOP) == installedToken)
  }

  /** A shop with no id still reaches the monolith, which keeps the id it has rather than being told a made-up `0`. */
  @Test
  fun `a failing identity lookup forwards a null shop id to the monolith`() = runBlocking {
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService(ACME_SHOP).apply {
      shopIdentityResult = Failure(ShopifyError.Network("shop identity unreachable"))
    }
    installShop(shopify, monolith, InMemoryShopTokenStore(), installedToken, everyScope, CALLBACK_URL)

    assert(monolith.putStoreApiKeyCalls.single().shopifyShopRef == null)
  }

  /** A pending installation is held under the shop's id, which only Shopify's answer gives: without it nothing is sent. */
  @Test
  fun `a public app's install whose identity lookup failed is not held, and fails without a status`() = runBlocking {
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService(ACME_SHOP).apply {
      shopIdentityResult = Failure(ShopifyError.Network("shop identity unreachable"))
    }
    val report = installShop(
      shopify,
      monolith,
      InMemoryShopTokenStore(),
      installedToken,
      everyScope,
      CALLBACK_URL,
      holdAsPendingInstallation = true,
    )

    assert(report.monolithPersist == MonolithPersistOutcome.Failed(httpStatus = null, detail = null, storeNotFound = false))
    assert(monolith.putPendingInstallationCalls.isEmpty())
    assert(monolith.putStoreApiKeyCalls.isEmpty())
  }

  /**
   * A held install's token is no store's until a retailer claims it, and the retailer may discard it instead: cached, it
   * would outlive that discard on this instance. The callback remembered it to build the Shopify service, so it leaves
   * the cache under that shop too, and under the canonical domain it is never put.
   */
  @Test
  fun `a public app's held install leaves its token in no cache, under either domain`() = runBlocking {
    val tokens = InMemoryShopTokenStore().apply { remember(ACME_SHOP, installedToken) }
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService(ACME_SHOP).apply {
      shopIdentityResult = Success(testShopIdentity(shopRef = ShopifyShopRef(9988L), domain = CANONICAL_ACME_SHOP))
    }

    val report = installShop(
      shopify,
      monolith,
      tokens,
      installedToken,
      everyScope,
      CALLBACK_URL,
      holdAsPendingInstallation = true,
    )

    assert(report.monolithPersist == MonolithPersistOutcome.HeldForClaim)
    assert(monolith.putPendingInstallationCalls.single().apiKey == installedToken.value)
    assert(tokens.cached(ACME_SHOP) == null)
    assert(tokens.cached(CANONICAL_ACME_SHOP) == null)
  }

  /** Nor when the monolith did not hold it: then the token is nobody's at all. */
  @Test
  fun `a public app's install the monolith did not hold leaves its token in no cache either`() = runBlocking {
    val tokens = InMemoryShopTokenStore().apply { remember(ACME_SHOP, installedToken) }
    val monolith = FakeMonolithService().apply { putPendingInstallationStatus = 500 }

    val report = installShop(
      FakeShopifyGraphqlService(ACME_SHOP),
      monolith,
      tokens,
      installedToken,
      everyScope,
      CALLBACK_URL,
      holdAsPendingInstallation = true,
    )

    assert(report.monolithPersist is MonolithPersistOutcome.Failed)
    assert(tokens.cached(ACME_SHOP) == null)
  }

  /** The monolith's own message is the one detail the page may show: it says nothing of the hosts in between. */
  @Test
  fun `a rejected monolith persist is reported with its status and the monolith's message`() = runBlocking {
    val monolith = FakeMonolithService().apply { putStoreApiKeyStatus = 500 }
    val tokens = InMemoryShopTokenStore()
    val report = installShop(FakeShopifyGraphqlService(ACME_SHOP), monolith, tokens, installedToken, everyScope, CALLBACK_URL)

    val expected = MonolithPersistOutcome.Failed(httpStatus = 500, detail = "forced fail", storeNotFound = false)
    assert(report.monolithPersist == expected)
    // The install continues: the token is ours whether or not the monolith took it.
    assert(tokens.cached(ACME_SHOP) == installedToken)
  }

  /**
   * No status is how the page tells "the monolith did not answer" from "the monolith said no".
   * The transport's complaint names the host and port it failed to reach, so it stays in the log.
   */
  @Test
  fun `a monolith that does not answer the persist is reported without a status or a detail`() = runBlocking {
    val monolith = FakeMonolithService().apply { putStoreApiKeyTransportFailure = true }
    val tokens = InMemoryShopTokenStore()
    val report = installShop(FakeShopifyGraphqlService(ACME_SHOP), monolith, tokens, installedToken, everyScope, CALLBACK_URL)

    val expected = MonolithPersistOutcome.Failed(httpStatus = null, detail = null, storeNotFound = false)
    assert(report.monolithPersist == expected)
    assert(monolith.putStoreApiKeyCalls.size == 1)
    assert(tokens.cached(ACME_SHOP) == installedToken)
  }

  @Test
  fun `the monolith's own 404 is a store it does not know`() = runBlocking {
    val monolith = FakeMonolithService().apply { putStoreApiKeyStatus = 404 }
    val report = installShop(FakeShopifyGraphqlService(ACME_SHOP), monolith, InMemoryShopTokenStore(), installedToken, everyScope, CALLBACK_URL)

    val expected = MonolithPersistOutcome.Failed(httpStatus = 404, detail = "Store not found.", storeNotFound = true)
    assert(report.monolithPersist == expected)
  }

  /**
   * A router answers `404` too, when `MONOLITH_BASE_URL` names the wrong host or path.
   * The store may well exist then, and the page it sends back is no message for the merchant.
   */
  @Test
  fun `a 404 without the contract's envelope is no unknown store and carries no detail`() = runBlocking {
    val monolith = FakeMonolithService().apply {
      putStoreApiKeyStatus = 404
      putStoreApiKeyErrorBody = "<html><body><h1>Not Found</h1>upstream host 10.0.3.7</body></html>"
    }
    val report = installShop(FakeShopifyGraphqlService(ACME_SHOP), monolith, InMemoryShopTokenStore(), installedToken, everyScope, CALLBACK_URL)

    val expected = MonolithPersistOutcome.Failed(httpStatus = 404, detail = null, storeNotFound = false)
    assert(report.monolithPersist == expected)
  }

  @Test
  fun `a failing product count leaves the count unknown rather than zero`() = runBlocking {
    val shopify = FakeShopifyGraphqlService(ACME_SHOP).apply {
      productCountResult = Failure(ShopifyError.GraphqlError("Throttled"))
    }
    val report = installShop(shopify, FakeMonolithService(), InMemoryShopTokenStore(), installedToken, everyScope, CALLBACK_URL)

    // Null and 0 mean different things on the page: "could not ask" versus "the catalog is empty".
    assert(report.productCount == null)
  }

  @Test
  fun `a webhook topic that cannot be registered is named in the report`() = runBlocking {
    val shopify = FakeShopifyGraphqlService(ACME_SHOP).apply {
      registerWebhookResult = Failure(ShopifyError.UserError(listOf("address is not allowed")))
    }
    val report = installShop(shopify, FakeMonolithService(), InMemoryShopTokenStore(), installedToken, everyScope, CALLBACK_URL)

    assert(report.webhooks.addedCount == 0)
    assert(report.webhooks.failures.size == report.webhooks.topics.size)
    assert(report.webhooks.failures.all { "address is not allowed" in (it.status as WebhookTopicStatus.Failed).error })
  }

  /**
   * Shopify may redirect for one host while the shop's canonical `myshopify.com` host is another,
   * and a webhook arrives under the latter: that is the domain the token has to be found under.
   */
  @Test
  fun `the token is remembered under the canonical domain Shopify reports, not only the callback shop`() = runBlocking {
    val canonical = CANONICAL_ACME_SHOP
    val tokens = InMemoryShopTokenStore()
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService(ACME_SHOP).apply {
      shopIdentityResult = Success(testShopIdentity(shopRef = ShopifyShopRef(9988L), domain = canonical))
    }

    val report = installShop(shopify, monolith, tokens, installedToken, everyScope, CALLBACK_URL)

    assert(report.shop == canonical)
    assert(tokens.cached(canonical) == installedToken)
    assert(monolith.putStoreApiKeyCalls.single().shopifySubdomain == "acme-canonical")
  }

  @Test
  fun `the callback url the webhooks were registered for is carried into the report`() = runBlocking {

    val report = installShop(
      FakeShopifyGraphqlService(ACME_SHOP),
      FakeMonolithService(),
      InMemoryShopTokenStore(),
      installedToken,
      everyScope,
      CALLBACK_URL,
    )
    assert(report.webhookCallbackUrl == CALLBACK_URL)
  }

  /** The merchant approved less than was asked for: the token still does what its scopes cover, so nothing is skipped. */
  @Test
  fun `a grant without a required scope is reported, and every install step runs anyway`() = runBlocking {
    val tokens = InMemoryShopTokenStore()
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService(ACME_SHOP)
    val report = installShop(shopify, monolith, tokens, installedToken, everyScope - "write_fulfillments", CALLBACK_URL)

    assert(report.accessScopes.missing == listOf(ShopifyAccessScope.WRITE_FULFILLMENTS))
    assert(tokens.cached(ACME_SHOP) == installedToken)
    assert(monolith.putStoreApiKeyCalls.size == 1)
    assert(shopify.registerWebhookCalls.size == ShopifyWebhookTopic.known.size)
  }

  @Test
  fun `a grant of every required scope reports nothing missing`() = runBlocking {
    val report = installShop(FakeShopifyGraphqlService(ACME_SHOP), FakeMonolithService(), InMemoryShopTokenStore(), installedToken, everyScope, CALLBACK_URL)

    assert(report.accessScopes.isComplete)
  }

  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `a grant without required scopes logs one warn line naming them`() {
    val granted = everyScope - "write_fulfillments" - "write_third_party_fulfillment_orders"
    val lines = capturingLogs {
      runBlocking { installShop(FakeShopifyGraphqlService(ACME_SHOP), FakeMonolithService(), InMemoryShopTokenStore(), installedToken, granted, CALLBACK_URL) }
    }

    val scopeLines = lines.filter { "OAuth grant lacks required scopes" in it }
    assert(scopeLines.size == 1)
    assert(scopeLines.single().startsWith("WARN OAuth grant lacks required scopes missing=write_third_party_fulfillment_orders,write_fulfillments {"))
  }

  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `a complete grant logs no scope line`() {
    val lines = capturingLogs {
      runBlocking { installShop(FakeShopifyGraphqlService(ACME_SHOP), FakeMonolithService(), InMemoryShopTokenStore(), installedToken, everyScope, CALLBACK_URL) }
    }

    assert(lines.none { "OAuth grant lacks required scopes" in it })
  }

  /** The merchant's browser waits for the page; a hanging monolith must not keep it waiting past the budget. */
  @Test
  fun `a monolith that hangs is cut short at the budget and the install still renders a report`() = runBlocking {
    val monolith = FakeMonolithService().apply { putStoreApiKeyDelay = 1.minutes }
    val tokens = InMemoryShopTokenStore()
    val started = TimeSource.Monotonic.markNow()
    val report = installShop(
      FakeShopifyGraphqlService(ACME_SHOP), monolith, tokens, installedToken, everyScope, CALLBACK_URL,
      budget = 200.milliseconds,
    )

    assert(started.elapsedNow() < 5_000.milliseconds)
    assert(report.monolithPersist == MonolithPersistOutcome.Failed(httpStatus = null, detail = null, storeNotFound = false))
    assert(tokens.cached(ACME_SHOP) == installedToken)
  }

  /** A registration cut short may have subscribed some topics: it is reported failed rather than guessed at. */
  @Test
  fun `a webhook registration that hangs is reported as failed for every topic`() = runBlocking {
    val shopify = FakeShopifyGraphqlService(ACME_SHOP).apply { webhookSubscriptionsDelay = 1.minutes }
    val report = installShop(
      shopify, FakeMonolithService(), InMemoryShopTokenStore(), installedToken, everyScope, CALLBACK_URL,
      budget = 200.milliseconds,
    )

    assert(report.webhooks.topics.isNotEmpty())
    assert(report.webhooks.failures.size == report.webhooks.topics.size)
    assert(report.productCount == null)
  }

  /** The token reaches the monolith before anything else may use up the budget. */
  @Test
  fun `the token is persisted before the webhooks are registered`() = runBlocking {
    val monolith = FakeMonolithService()
    val shopify = FakeShopifyGraphqlService(ACME_SHOP).apply { webhookSubscriptionsDelay = 1.minutes }
    installShop(shopify, monolith, InMemoryShopTokenStore(), installedToken, everyScope, CALLBACK_URL, budget = 200.milliseconds)

    assert(monolith.putStoreApiKeyCalls.size == 1)
  }
}
