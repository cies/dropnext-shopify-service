package dropnext.dss.lib.shopify.oauth

import dev.forkhandles.result4k.Result
import dropnext.dss.domain.ShopDomain
import dropnext.dss.domain.ShopifyAdminToken
import dropnext.dss.domain.ShopifyRefreshToken
import java.time.Instant


/**
 * The three pre-token OAuth operations the custom app's installation flow needs: the authorize redirect, the
 * signed `state` that defends the callback against CSRF and replay, and the code exchange; the public app's token
 * exchange, which Shopify's managed installation leaves to the embedded page; and the refresh of an
 * expiring token, which the monolith asks for, as only this service holds the app's client secret.
 * [HttpShopifyOAuthService] talks to Shopify; `FakeShopifyOAuthService` (in `test/`) answers what a test
 * configured, so a callback test needs no fake Shopify server just to sign a state.
 */
interface ShopifyOAuthService {
  /** The URL a merchant is redirected to so they grant the app access, carrying the signed [state]. */
  fun authorizeUrl(shop: ShopDomain, state: String): String

  /** A short-lived, signed `state` for [shop]; [now] is a parameter so a test can sign in the past. */
  fun signedState(shop: ShopDomain, now: Instant = Instant.now()): String

  /** Whether [state] was produced by [signedState] for [expectedShop] and has not expired at [now]. */
  fun isSignedStateValid(state: String, expectedShop: ShopDomain, now: Instant = Instant.now()): Boolean

  /**
   * Trades the authorization [code] Shopify sent to the callback for the shop's offline Admin token, asked for as an
   * expiring one, and the scopes granted with it.
   */
  suspend fun exchangeCode(shop: ShopDomain, code: String): OAuthResult<ShopifyAccessGrant>

  /**
   * Trades an ID token App Bridge issued to the embedded page for the shop's offline Admin token, asked for as an
   * expiring one. Shopify keeps one such token per app and shop: the new one retires whatever was issued before.
   * [shop] is the one the verified ID token named, never one from the request.
   */
  suspend fun exchangeIdToken(shop: ShopDomain, idToken: String): OAuthResult<ShopifyAccessGrant>

  /**
   * Trades [refreshToken] for the shop's next access token and refresh token. Shopify's final refusal of the refresh
   * token is [OAuthError.RefreshTokenRefused]; any other refusal is [OAuthError.RefreshRejected], and no answer
   * [OAuthError.Transport].
   */
  suspend fun refreshAccessToken(shop: ShopDomain, refreshToken: ShopifyRefreshToken): OAuthResult<RefreshedShopifyToken>
}

typealias OAuthResult<T> = Result<T, OAuthError>

/**
 * What a code exchange yields. A merchant can grant less than the install asked for, so the scopes travel with the token.
 * [expiry] is null for a non-expiring token.
 */
data class ShopifyAccessGrant(
  val token: ShopifyAdminToken,
  val scopeHandles: List<String>,
  val expiry: ShopifyTokenExpiry? = null,
)

/** What a refresh yields: always an expiring token, as Shopify answers every refresh with a new pair. */
data class RefreshedShopifyToken(val token: ShopifyAdminToken, val expiry: ShopifyTokenExpiry)

/**
 * What makes a token an expiring one: when it expires, and the refresh token the monolith buys the next pair with.
 * The lifetimes are Shopify's, in seconds, as the monolith takes them; [expiresAt] counts [expiresInSeconds] from
 * Shopify's answer. Prints no token.
 */
data class ShopifyTokenExpiry(
  val expiresAt: Instant,
  val expiresInSeconds: Long,
  val refreshToken: ShopifyRefreshToken,
  val refreshTokenExpiresInSeconds: Long,
)

/**
 * Why a code exchange, a token exchange or a refresh produced no token. For the code exchange, two shapes because the
 * callback answers them differently: a refused code is the merchant's to redo (start the install again, a `4xx`), no
 * answer is upstream (a `502`). The token exchange has its own refusal, and a refresh adds the two ways Shopify refuses
 * one.
 */
sealed interface OAuthError {
  val message: String

  /** Shopify answered a `4xx`: the code was used, expired, or issued to another app. Only a new install fixes it. */
  data class CodeRejected(val httpStatus: Int) : OAuthError {
    override val message: String get() = "Shopify refused the authorization code (HTTP $httpStatus)"
  }

  /**
   * Shopify refused the ID token in a token exchange (a `400` as documented, or another `4xx` but `408` and `429`):
   * expired, or not issued for this app. Not retried: the page asks App Bridge for a fresh one.
   */
  data class IdTokenRejected(val httpStatus: Int) : OAuthError {
    override val message: String get() = "Shopify refused the ID token (HTTP $httpStatus)"
  }

  /** No usable answer: a transport failure, a `5xx`, throttling, or a `2xx` body that is not a token. */
  data class Transport(override val message: String) : OAuthError

  /**
   * Shopify refused the refresh token for good (expired, used, unknown or revoked): a `401` with
   * `{"error": "invalid_request"}`, its one answer for all of these. The store has to be reconnected.
   */
  data object RefreshTokenRefused : OAuthError {
    override val message: String = "Shopify refused the refresh token for good"
  }

  /**
   * Shopify refused the refresh some other way: a wrong client id or secret, a malformed request. Ours to fix, never the
   * merchant's, so the refresh token is not given up on. [errorCode] is Shopify's `error`, when it named one.
   */
  data class RefreshRejected(val httpStatus: Int, val errorCode: String?) : OAuthError {
    override val message: String get() = "Shopify refused to refresh the token (HTTP $httpStatus, error=$errorCode)"
  }
}
