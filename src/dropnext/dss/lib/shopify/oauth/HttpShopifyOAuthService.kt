package dropnext.dss.lib.shopify.oauth

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import dropnext.dss.domain.ShopDomain
import dropnext.dss.domain.ShopifyAccessScope
import dropnext.dss.domain.ShopifyAdminToken
import dropnext.dss.domain.ShopifyAppSecret
import dropnext.dss.domain.ShopifyRefreshToken
import dropnext.dss.lib.crypto.constantTimeEquals
import dropnext.dss.lib.crypto.hmacSha256
import dropnext.dss.lib.json.AppJson
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.request.accept
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.isSuccess
import io.ktor.http.parameters
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.time.Clock
import java.time.Instant
import java.io.IOException
import java.util.Base64
import kotlinx.serialization.SerialName
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive


private val log = KotlinLogging.logger {}

/** TTL for the OAuth `state` parameter. Five minutes is plenty for a single installation round-trip. */
private const val OAUTH_STATE_TTL_SECONDS = 300L

/**
 * The [ShopifyOAuthService] that talks to Shopify. The `state` is an HMAC over `shop|expiry|nonce` with the
 * app secret, so it needs no storage: a callback is trusted when its state verifies and has not expired.
 *
 * Stateless aside from the injected [HttpClient] and the app's credentials, so a single instance
 * is safe to share across requests.
 */
class HttpShopifyOAuthService(
  private val httpClient: HttpClient,
  private val clientId: String,
  private val clientSecret: ShopifyAppSecret,
  private val redirectUrl: String,
  /** When Shopify answered a token, which its lifetime counts from. */
  private val clock: Clock = Clock.systemUTC(),
) : ShopifyOAuthService {

  override fun authorizeUrl(shop: ShopDomain, state: String): String {
    val enc: (String) -> String = { URLEncoder.encode(it, StandardCharsets.UTF_8) }
    return buildString {
      append("https://")
      append(shop.normalizedShopifyHost)
      append(OutBoundShopifyOAuthPaths.adminOAuthAuthorize)
      append("?client_id=").append(enc(clientId))
      append("&scope=").append(enc(ShopifyAccessScope.entries.joinToString(",") { it.handle }))
      append("&redirect_uri=").append(enc(redirectUrl))
      append("&state=").append(enc(state))
    }
  }

  /**
   * A freshly signed `shop|expiry|nonce|hmac` state token. The expiry pins the validity window so a
   * leaked redirect cannot be replayed after [OAUTH_STATE_TTL_SECONDS].
   */
  override fun signedState(shop: ShopDomain, now: Instant): String {
    val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
    val noncePart = Base64.getUrlEncoder().withoutPadding().encodeToString(nonce)
    val expiresAt = now.epochSecond + OAUTH_STATE_TTL_SECONDS
    val payload = "${shop.normalizedShopifyHost}|$expiresAt|$noncePart"
    return "$payload|${sign(payload)}"
  }

  override fun isSignedStateValid(
    state: String,
    expectedShop: ShopDomain,
    now: Instant,
  ): Boolean {
    val parts = state.split('|')
    if (parts.size != 4) return false
    val shop = parts[0]
    val expiresAt = parts[1].toLongOrNull() ?: return false
    val nonce = parts[2]
    val signature = parts[3]
    if (shop != expectedShop.normalizedShopifyHost) return false
    if (expiresAt < now.epochSecond) return false
    return constantTimeEquals(sign("$shop|$expiresAt|$nonce"), signature)
  }

  /**
   * Sent form-encoded, as Shopify documents it: whether it reads `expiring` from a JSON body is not documented, and a
   * request it read without it would be answered a non-expiring token, which the App Store refuses of a public app.
   * Such a token is still taken (it works), with an `error` line, as a human has to find out why.
   *
   * A refused code is a `4xx` with a JSON error body; the status is checked before the body is decoded
   * as a token, because decoding that body used to make a refusal read as a network failure.
   *
   * Only an [IOException] is a transport failure. Anything else thrown here is a bug, and answering it as
   * "Shopify did not answer" would send the merchant back to Shopify for an install that fails the same way
   * again; it propagates to `StatusPages` and its `500` instead.
   */
  override suspend fun exchangeCode(shop: ShopDomain, code: String): OAuthResult<ShopifyAccessGrant> {
    val form = parameters {
      append("client_id", clientId)
      append("client_secret", clientSecret.value)
      append("code", code)
      append("expiring", EXPIRING_OFFLINE_TOKEN)
    }
    return grantFor(shop, form, "code exchange") { status -> OAuthError.CodeRejected(status.value) }
  }

  /**
   * Shopify's token exchange, form-encoded as the code exchange is, with the same answer. The ID token goes to Shopify
   * and nowhere else: a failure is logged by the caller with the shop and the status only.
   */
  override suspend fun exchangeIdToken(shop: ShopDomain, idToken: String): OAuthResult<ShopifyAccessGrant> {
    val form = parameters {
      append("client_id", clientId)
      append("client_secret", clientSecret.value)
      append("grant_type", TOKEN_EXCHANGE_GRANT_TYPE)
      append("subject_token", idToken)
      append("subject_token_type", ID_TOKEN_TYPE)
      append("requested_token_type", OFFLINE_ACCESS_TOKEN_TYPE)
      append("expiring", EXPIRING_OFFLINE_TOKEN)
    }
    return grantFor(shop, form, "token exchange") { status ->
      val comeBackLater = status == HttpStatusCode.RequestTimeout || status == HttpStatusCode.TooManyRequests
      if (comeBackLater) OAuthError.Transport("Shopify answered HTTP ${status.value}")
      else OAuthError.IdTokenRejected(status.value)
    }
  }

  /** Posts [form] to the shop's token endpoint: a `2xx` is a grant, a `4xx` what [refusal] makes of it, else no answer. */
  private suspend fun grantFor(
    shop: ShopDomain,
    form: Parameters,
    exchange: String,
    refusal: (HttpStatusCode) -> OAuthError,
  ): OAuthResult<ShopifyAccessGrant> {
    val url = "https://${shop.normalizedShopifyHost}${OutBoundShopifyOAuthPaths.adminOAuthAccessToken}"
    return try {
      val response = httpClient.submitForm(url, formParameters = form) { accept(ContentType.Application.Json) }
      val status = response.status
      when {
        status.isSuccess() -> tokenFrom(response).also { logNonExpiringToken(it, exchange) }
        status.value in 400..499 -> Failure(refusal(status))
        else -> Failure(OAuthError.Transport("Shopify answered HTTP ${status.value}"))
      }
    } catch (e: IOException) {
      Failure(OAuthError.Transport(e.message ?: "OAuth $exchange failed"))
    }
  }

  /**
   * Form-encoded, as the code exchange above. Only Shopify's `401` with `{"error": "invalid_request"}` is final: its one answer for a refresh
   * token that is expired, used, unknown or revoked. Any other `4xx` (a wrong client secret, a malformed request) is
   * ours to fix and leaves the refresh token alone; `408` and `429` ask to come back, so they are no answer, as a `5xx` is.
   */
  override suspend fun refreshAccessToken(
    shop: ShopDomain,
    refreshToken: ShopifyRefreshToken,
  ): OAuthResult<RefreshedShopifyToken> {
    val url = "https://${shop.normalizedShopifyHost}${OutBoundShopifyOAuthPaths.adminOAuthAccessToken}"
    val form = parameters {
      append("client_id", clientId)
      append("client_secret", clientSecret.value)
      append("grant_type", REFRESH_TOKEN_GRANT_TYPE)
      append("refresh_token", refreshToken.value)
    }
    return try {
      val response = httpClient.submitForm(url, formParameters = form) { accept(ContentType.Application.Json) }
      val status = response.status
      when {
        status.isSuccess() -> refreshedTokenFrom(response)
        status == HttpStatusCode.RequestTimeout || status == HttpStatusCode.TooManyRequests ->
          Failure(OAuthError.Transport("Shopify answered HTTP ${status.value}"))
        status.value in 400..499 -> {
          val errorCode = errorCodeOf(response.bodyAsText())
          val refused = status == HttpStatusCode.Unauthorized && errorCode == REFRESH_TOKEN_REFUSED_ERROR
          Failure(if (refused) OAuthError.RefreshTokenRefused else OAuthError.RefreshRejected(status.value, errorCode))
        }
        else -> Failure(OAuthError.Transport("Shopify answered HTTP ${status.value}"))
      }
    } catch (e: IOException) {
      Failure(OAuthError.Transport(e.message ?: "Token refresh failed"))
    }
  }

  private fun logNonExpiringToken(grant: OAuthResult<ShopifyAccessGrant>, exchange: String) {
    if (grant is Success && grant.value.expiry == null) {
      log.error { "Shopify answered a non-expiring token to a $exchange that asked for an expiring one" }
    }
  }

  private suspend fun refreshedTokenFrom(response: HttpResponse): OAuthResult<RefreshedShopifyToken> =
    when (val grant = tokenFrom(response, requireScope = false)) {
      is Failure -> grant
      is Success -> grant.value.expiry
        ?.let { Success(RefreshedShopifyToken(grant.value.token, it)) }
        ?: Failure(OAuthError.Transport("Shopify's token refresh answer lacks the new pair"))
    }

  /**
   * Shopify's `error`, when the body is the JSON error it documents and the value has the shape of an error code;
   * anything else is not repeated, since it ends up in a log line.
   */
  private fun errorCodeOf(body: String): String? =
    runCatching { AppJson.parseToJsonElement(body).jsonObject["error"]?.jsonPrimitive?.contentOrNull }
      .getOrNull()
      ?.takeIf { errorCodeShape.matches(it) }

  /**
   * The token, the granted scopes and, for an expiring token, its expiry and refresh token, out of a `2xx`. A body that
   * does not decode is answered without the decoder's complaint: that quotes the body it could not read, and this body
   * carries the access token, which must never reach a log line. A body without the expiring token's fields (a Shopify
   * that answered a non-expiring token after all) is still a token, with no expiry.
   */
  private suspend fun tokenFrom(response: HttpResponse, requireScope: Boolean = true): OAuthResult<ShopifyAccessGrant> {
    val answeredAt = clock.instant()
    val body = response.bodyAsText()
    return try {
      val decoded = AppJson.decodeFromString(OAuthAccessTokenResponse.serializer(), body)
      if (decoded.scope == null && requireScope) {
        return Failure(OAuthError.Transport("Shopify's token response was not the expected JSON"))
      }
      val scopeHandles = decoded.scope.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
      Success(ShopifyAccessGrant(ShopifyAdminToken(decoded.accessToken), scopeHandles, decoded.expiryFrom(answeredAt)))
    } catch (_: SerializationException) {
      Failure(OAuthError.Transport("Shopify's token response was not the expected JSON"))
    }
  }

  private fun OAuthAccessTokenResponse.expiryFrom(answeredAt: Instant): ShopifyTokenExpiry? {
    val expiresIn = expiresIn?.takeIf { it > 0 }
    val refreshToken = refreshToken?.takeIf { it.isNotBlank() }
    val refreshTokenExpiresIn = refreshTokenExpiresIn?.takeIf { it > 0 }
    if (expiresIn == null || refreshToken == null || refreshTokenExpiresIn == null) {
      if (expiresIn != null || refreshToken != null || refreshTokenExpiresIn != null) {
        log.warn { "Shopify answered part of an expiring token: kept as a token without an expiry" }
      }
      return null
    }
    return ShopifyTokenExpiry(
      expiresAt = answeredAt.plusSeconds(expiresIn),
      expiresInSeconds = expiresIn,
      refreshToken = ShopifyRefreshToken(refreshToken),
      refreshTokenExpiresInSeconds = refreshTokenExpiresIn,
    )
  }

  private fun sign(payload: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(hmacSha256(clientSecret.value, payload))
}

private const val REFRESH_TOKEN_GRANT_TYPE = "refresh_token"

/** Shopify's token exchange (RFC 8693): an ID token in, the shop's offline Admin token out. */
private const val TOKEN_EXCHANGE_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:token-exchange"
private const val ID_TOKEN_TYPE = "urn:ietf:params:oauth:token-type:id_token"
private const val OFFLINE_ACCESS_TOKEN_TYPE = "urn:shopify:params:oauth:token-type:offline-access-token"

/** Shopify's `error` in its `401` for a refresh token it will never take again. */
private const val REFRESH_TOKEN_REFUSED_ERROR = "invalid_request"

private val errorCodeShape = Regex("[a-z_]{1,64}")

/**
 * Asks for an expiring offline token: one hour, with a refresh token of 90 days, which the App Store requires of a
 * public app.
 */
private const val EXPIRING_OFFLINE_TOKEN = "1"

/**
 * The wire shape of Shopify's token response; the tokens are wrapped in their secret types as soon as they are decoded.
 * The last three come with an expiring token only.
 */
@Serializable
private data class OAuthAccessTokenResponse(
  @SerialName("access_token")
  val accessToken: String,

  /** Always in a code exchange's answer, which fails without it; a refresh's answer is not documented to carry it. */
  @SerialName("scope")
  val scope: String? = null,

  @SerialName("expires_in")
  val expiresIn: Long? = null,

  @SerialName("refresh_token")
  val refreshToken: String? = null,

  @SerialName("refresh_token_expires_in")
  val refreshTokenExpiresIn: Long? = null,
)
