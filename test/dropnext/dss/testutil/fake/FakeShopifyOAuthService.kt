package dropnext.dss.testutil.fake

import dev.forkhandles.result4k.Success
import dropnext.dss.domain.ShopDomain
import dropnext.dss.domain.ShopifyAccessScope
import dropnext.dss.domain.ShopifyAdminToken
import dropnext.dss.domain.ShopifyRefreshToken
import dropnext.dss.lib.shopify.oauth.OAuthResult
import dropnext.dss.lib.shopify.oauth.RefreshedShopifyToken
import dropnext.dss.lib.shopify.oauth.ShopifyAccessGrant
import dropnext.dss.lib.shopify.oauth.ShopifyOAuthService
import dropnext.dss.lib.shopify.oauth.ShopifyTokenExpiry
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList


/**
 * In-memory [ShopifyOAuthService]: the state is a plain string per shop, so a callback test signs one
 * without a fake Shopify server and a rewriting client, and the code exchange answers what the test
 * configured. Expiry and tampering of the real signature are the Http implementation's, tested there.
 */
class FakeShopifyOAuthService : ShopifyOAuthService, RecordingFake {

  var exchangeCodeResult: OAuthResult<ShopifyAccessGrant> = Success(completeGrant())
  val exchangeCodeCalls: MutableList<RecordedCodeExchange> = mutableListOf()

  override fun authorizeUrl(shop: ShopDomain, state: String): String =
    "https://${shop.normalizedShopifyHost}/admin/oauth/authorize?client_id=fake&state=$state"

  override fun signedState(shop: ShopDomain, now: Instant): String = "state-for-${shop.normalizedShopifyHost}"

  override fun isSignedStateValid(state: String, expectedShop: ShopDomain, now: Instant): Boolean =
    state == signedState(expectedShop, now)

  override suspend fun exchangeCode(shop: ShopDomain, code: String): OAuthResult<ShopifyAccessGrant> {
    exchangeCodeCalls.add(RecordedCodeExchange(shop = shop, code = code))
    return exchangeCodeResult
  }

  /** What a token exchange answers: the complete grant, unless a test set another. */
  var exchangeIdTokenResult: OAuthResult<ShopifyAccessGrant> = Success(completeGrant())
  val exchangeIdTokenCalls: MutableList<RecordedIdTokenExchange> = CopyOnWriteArrayList()

  /** Runs inside each token exchange once it is recorded: a test holds an exchange in flight with it. */
  var whileExchangingIdToken: suspend () -> Unit = {}

  override suspend fun exchangeIdToken(shop: ShopDomain, idToken: String): OAuthResult<ShopifyAccessGrant> {
    exchangeIdTokenCalls.add(RecordedIdTokenExchange(shop, idToken))
    whileExchangingIdToken()
    return exchangeIdTokenResult
  }

  /** What a refresh answers: a new pair, `shpat_fake_refreshed` and `shprt_fake_refreshed`, unless a test set a failure. */
  var refreshAccessTokenResult: OAuthResult<RefreshedShopifyToken> = Success(refreshedToken())
  val refreshAccessTokenCalls: MutableList<RecordedRefresh> = CopyOnWriteArrayList()

  override suspend fun refreshAccessToken(shop: ShopDomain, refreshToken: ShopifyRefreshToken): OAuthResult<RefreshedShopifyToken> {
    refreshAccessTokenCalls.add(RecordedRefresh(shop, refreshToken))
    return refreshAccessTokenResult
  }

  override fun clear() {
    exchangeCodeCalls.clear()
    exchangeCodeResult = Success(completeGrant())
    refreshAccessTokenCalls.clear()
    refreshAccessTokenResult = Success(refreshedToken())
    exchangeIdTokenCalls.clear()
    exchangeIdTokenResult = Success(completeGrant())
    whileExchangingIdToken = {}
  }
}

data class RecordedCodeExchange(val shop: ShopDomain, val code: String)

data class RecordedIdTokenExchange(val shop: ShopDomain, val idToken: String)

data class RecordedRefresh(val shop: ShopDomain, val refreshToken: ShopifyRefreshToken)

private fun refreshedToken(): RefreshedShopifyToken =
  RefreshedShopifyToken(
    token = ShopifyAdminToken("shpat_fake_refreshed"),
    expiry = ShopifyTokenExpiry(
      expiresAt = Instant.parse("2026-12-03T13:00:00Z"),
      expiresInSeconds = 3600,
      refreshToken = ShopifyRefreshToken("shprt_fake_refreshed"),
      refreshTokenExpiresInSeconds = 7776000,
    ),
  )

/** The fake's token with every scope the install asks for, so a callback test sees a complete grant unless it sets another. */
private fun completeGrant(): ShopifyAccessGrant =
  ShopifyAccessGrant(ShopifyAdminToken("shpat_fake_admin_token"), ShopifyAccessScope.entries.map { it.handle })
