package dropnext.dss.workflow

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import dropnext.dss.domain.EmbeddedAppState
import dropnext.dss.domain.MonolithPersistOutcome
import dropnext.dss.domain.ShopifyAccessScope
import dropnext.dss.domain.ShopifyAdminToken
import dropnext.dss.lib.monolith.PendingInstallation
import dropnext.dss.lib.shopify.graphql.ShopifyError
import dropnext.dss.lib.shopify.oauth.OAuthError
import dropnext.dss.lib.shopify.oauth.ShopifyAccessGrant
import dropnext.dss.lib.shopify.token.InMemoryShopTokenStore
import dropnext.dss.testutil.fake.FakeMonolithService
import dropnext.dss.testutil.fake.FakeShopifyGraphqlService
import dropnext.dss.testutil.fake.FakeShopifyGraphqlServiceFactory
import dropnext.dss.testutil.fake.FakeShopifyOAuthService
import dropnext.dss.testutil.fixture.ACME_SHOP
import dropnext.dss.testutil.helper.GLOBAL_LOG_REGISTRY
import dropnext.dss.testutil.helper.capturingLogs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock


private const val CALLBACK_URL = "https://dss.test/webhooks/shopify"
private const val ID_TOKEN = "id-token-of-acme"
private val everyScope = ShopifyAccessScope.entries.map { it.handle }


/**
 * The public app's install, which Shopify leaves to the embedded page. Shopify keeps one current token per app and
 * shop, so what is tested first is when nothing is exchanged: a token exchange while a store holds a working token would
 * disconnect that store at its next refresh.
 */
class InstallShopByTokenExchangeTest {

  private val oauth = FakeShopifyOAuthService()
  private val monolith = FakeMonolithService()
  private val shopify = FakeShopifyGraphqlService(ACME_SHOP)
  private val tokens = InMemoryShopTokenStore()
  private val locks = ShopInstallLocks()

  private suspend fun install(): TokenExchangeOutcome =
    installShopByTokenExchange(
      ACME_SHOP,
      ID_TOKEN,
      oauth,
      monolith,
      FakeShopifyGraphqlServiceFactory(shopify),
      tokens,
      CALLBACK_URL,
      locks,
    )

  // ---------- nothing to exchange ----------

  @Test
  fun `a pending installation is not exchanged again`() = runBlocking {
    monolith.pendingInstallation = PendingInstallation(claimed = false)

    val outcome = install()

    assert(outcome == TokenExchangeOutcome.NotExchanged(EmbeddedAppState.AwaitingClaim))
    assert(oauth.exchangeIdTokenCalls.isEmpty())
  }

  /** The case the whole design turns on: the exchange would retire the store's working token. */
  @Test
  fun `a connected store is not exchanged for`() = runBlocking {
    val outcome = install()

    assert(outcome is TokenExchangeOutcome.NotExchanged)
    assert((outcome as TokenExchangeOutcome.NotExchanged).state is EmbeddedAppState.Connected)
    assert(oauth.exchangeIdTokenCalls.isEmpty())
  }

  @Test
  fun `a monolith that cannot be asked exchanges nothing`() = runBlocking {
    monolith.getPendingInstallationTransportFailure = true

    val outcome = install()

    assert(outcome == TokenExchangeOutcome.NotExchanged(EmbeddedAppState.Unavailable))
    assert(oauth.exchangeIdTokenCalls.isEmpty())
  }

  @Test
  fun `a store whose scopes Shopify cannot answer for now exchanges nothing`() = runBlocking {
    shopify.accessScopeHandlesResult = Failure(ShopifyError.HttpError(503))

    val outcome = install()

    assert(outcome == TokenExchangeOutcome.NotExchanged(EmbeddedAppState.Unavailable))
    assert(oauth.exchangeIdTokenCalls.isEmpty())
  }

  // ---------- held for a retailer's claim ----------

  @Test
  fun `a shop without a store exchanges the ID token and holds the install for a retailer`() = runBlocking {
    monolith.getStoreReturnsNotFound = true

    val outcome = install()

    assert(oauth.exchangeIdTokenCalls.single().shop == ACME_SHOP)
    assert(oauth.exchangeIdTokenCalls.single().idToken == ID_TOKEN)
    assert(outcome is TokenExchangeOutcome.Installed)
    assert((outcome as TokenExchangeOutcome.Installed).report.monolithPersist == MonolithPersistOutcome.HeldForClaim)
    assert(monolith.putPendingInstallationCalls.single().apiKey == "shpat_fake_admin_token")
    assert(monolith.putStoreApiKeyCalls.isEmpty())
    // Until a retailer claims it, no store holds the token, and neither does the cache.
    assert(tokens.cached(ACME_SHOP) == null)
  }

  @Test
  fun `a store without a token holds the install for a retailer`() = runBlocking {
    monolith.getStoreToken = null

    val outcome = install()

    assert((outcome as TokenExchangeOutcome.Installed).report.monolithPersist == MonolithPersistOutcome.HeldForClaim)
    assert(monolith.putStoreApiKeyCalls.isEmpty())
  }

  /**
   * A token Shopify refuses (an uninstall, a store connected through another app) may be a shop that changed hands:
   * a retailer confirms it, as for a reinstall.
   */
  @Test
  fun `a store whose token Shopify refuses or forbids holds the install for a retailer`() = runBlocking {
    listOf(ShopifyError.TokenRejected(401), ShopifyError.HttpError(403)).forEach { refusal ->
      monolith.clear()
      oauth.clear()
      shopify.accessScopeHandlesResult = Failure(refusal)

      val outcome = install()

      assert(oauth.exchangeIdTokenCalls.size == 1) { "$refusal" }
      assert((outcome as TokenExchangeOutcome.Installed).report.monolithPersist == MonolithPersistOutcome.HeldForClaim)
      assert(monolith.putStoreApiKeyCalls.isEmpty())
    }
  }

  // ---------- straight onto the store ----------

  /**
   * A store whose token works but whose grant lacks a scope: the new token retires the store's, so it has to land on the
   * store at once. A pending installation would leave the store with a dead token until someone claimed it.
   */
  @Test
  fun `a store whose grant lacks a scope gets the exchanged token directly`() = runBlocking {
    shopify.accessScopeHandlesResult = Success(everyScope - "write_fulfillments")

    val outcome = install()

    assert(oauth.exchangeIdTokenCalls.size == 1)
    val persisted = (outcome as TokenExchangeOutcome.Installed).report.monolithPersist
    assert(persisted is MonolithPersistOutcome.Persisted)
    assert(monolith.putStoreApiKeyCalls.single().apiKey == "shpat_fake_admin_token")
    assert(monolith.putPendingInstallationCalls.isEmpty())
    assert(tokens.cached(ACME_SHOP) == ShopifyAdminToken("shpat_fake_admin_token"))
  }

  // ---------- the exchange fails ----------

  @Test
  fun `an ID token Shopify refuses is answered as such, and nothing is persisted`() = runBlocking {
    monolith.getStoreReturnsNotFound = true
    oauth.exchangeIdTokenResult = Failure(OAuthError.IdTokenRejected(400))

    val outcome = install()

    assert(outcome == TokenExchangeOutcome.ExchangeFailed(OAuthError.IdTokenRejected(400)))
    assert(monolith.putPendingInstallationCalls.isEmpty())
    assert(tokens.cached(ACME_SHOP) == null)
  }

  @Test
  fun `a token endpoint that does not answer is answered as such, and nothing is persisted`() = runBlocking {
    monolith.getStoreReturnsNotFound = true
    oauth.exchangeIdTokenResult = Failure(OAuthError.Transport("Shopify answered HTTP 503"))

    val outcome = install()

    assert(outcome == TokenExchangeOutcome.ExchangeFailed(OAuthError.Transport("Shopify answered HTTP 503")))
    assert(monolith.putPendingInstallationCalls.isEmpty())
  }

  // ---------- two at once ----------

  /**
   * Two tabs opening the app at once: the second waits for the first, then finds its pending installation, so the
   * shop's token is exchanged once. Without the lock, the second would exchange too and retire the first one's token.
   */
  @Test
  fun `two installs of one shop at once exchange once`() = runBlocking {
    monolith.getStoreReturnsNotFound = true
    val release = CompletableDeferred<Unit>()
    oauth.whileExchangingIdToken = {
      release.await()
      // What the monolith answers from now on, once the first install's hold has reached it.
      monolith.pendingInstallation = PendingInstallation(claimed = false)
    }

    val first = async { install() }
    yield()
    val second = async { install() }
    // Lets the second run as far as it can: without the lock, into its own exchange.
    repeat(10) { yield() }
    release.complete(Unit)

    assert(first.await() is TokenExchangeOutcome.Installed)
    assert(second.await() == TokenExchangeOutcome.NotExchanged(EmbeddedAppState.AwaitingClaim))
    assert(oauth.exchangeIdTokenCalls.size == 1)
  }

  /** Another instance exchanged meanwhile: Shopify keeps the later token, and a human may need to know. */
  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `a pending installation that appeared during the exchange is replaced, with a warning`() {
    monolith.getStoreReturnsNotFound = true
    oauth.whileExchangingIdToken = { monolith.pendingInstallation = PendingInstallation(claimed = false) }

    val lines = capturingLogs { runBlocking { install() } }

    assert(monolith.putPendingInstallationCalls.size == 1)
    assert(lines.single { "A pending installation appeared during the token exchange" in it }.startsWith("WARN "))
  }

  @Test
  @ResourceLock(GLOBAL_LOG_REGISTRY)
  fun `the exchange logs neither the ID token nor the tokens it got`() {
    monolith.getStoreReturnsNotFound = true
    oauth.exchangeIdTokenResult = Success(
      ShopifyAccessGrant(ShopifyAdminToken("shpat_must_not_leak"), everyScope),
    )

    val lines = capturingLogs { runBlocking { install() } }

    assert(lines.none { ID_TOKEN in it })
    assert(lines.none { "shpat_must_not_leak" in it })
  }
}
