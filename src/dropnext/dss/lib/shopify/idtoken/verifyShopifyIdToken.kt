package dropnext.dss.lib.shopify.idtoken

import dropnext.dss.domain.ShopDomain
import dropnext.dss.domain.ShopifyAppSecret
import dropnext.dss.lib.crypto.constantTimeEquals
import dropnext.dss.lib.crypto.hmacSha256
import dropnext.dss.lib.json.AppJson
import java.net.URI
import java.net.URISyntaxException
import java.time.Duration
import java.time.Instant
import java.util.Base64
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull


/** Leeway on `exp` and `nbf`: Shopify's ID tokens live a minute, so a few seconds between its clock and ours count. */
val ID_TOKEN_CLOCK_SKEW: Duration = Duration.ofSeconds(5)

/** Far above what Shopify issues (well under a kilobyte); anything longer is refused before it is decoded. */
const val ID_TOKEN_MAX_LENGTH = 4096

private const val ID_TOKEN_ALGORITHM = "HS256"

private val base64UrlSegment = Regex("[A-Za-z0-9_-]+")

/**
 * Verifies an ID token App Bridge issued to the embedded page, with the checks Shopify lists: signed HS256 with the
 * app's [clientSecret], issued to [clientId], within its lifetime at [now], and naming one shop as both issuer and
 * destination. The first check that fails is the refusal. `sub`, `sid`, `jti` and `iat` are read for nothing: the token
 * proves which shop's admin asked, and that is all this service needs to know.
 */
fun verifyShopifyIdToken(
  token: String,
  clientId: String,
  clientSecret: ShopifyAppSecret,
  now: Instant,
): IdTokenVerification {
  val parts = token.takeIf { it.length <= ID_TOKEN_MAX_LENGTH }?.split('.')
  val wellFormed = parts != null && parts.size == 3 && parts.all { base64UrlSegment.matches(it) }
  if (!wellFormed) return refused(IdTokenRefusal.MALFORMED)
  val (encodedHeader, encodedPayload, signature) = parts
  val header = jsonObjectOf(encodedHeader) ?: return refused(IdTokenRefusal.MALFORMED)
  val claims = jsonObjectOf(encodedPayload) ?: return refused(IdTokenRefusal.MALFORMED)

  if (header.stringOf("alg") != ID_TOKEN_ALGORITHM) return refused(IdTokenRefusal.WRONG_ALGORITHM)

  val expectedSignature = Base64.getUrlEncoder().withoutPadding()
    .encodeToString(hmacSha256(clientSecret.value, "$encodedHeader.$encodedPayload"))
  if (!constantTimeEquals(expectedSignature, signature)) return refused(IdTokenRefusal.BAD_SIGNATURE)

  val audience = claims.stringOf("aud") ?: return refused(IdTokenRefusal.MALFORMED)
  if (audience != clientId) return refused(IdTokenRefusal.WRONG_AUDIENCE)

  val expiresAt = claims.instantOf("exp") ?: return refused(IdTokenRefusal.MALFORMED)
  val notBefore = claims.instantOf("nbf") ?: return refused(IdTokenRefusal.MALFORMED)
  if (!expiresAt.plus(ID_TOKEN_CLOCK_SKEW).isAfter(now)) return refused(IdTokenRefusal.EXPIRED)
  if (notBefore.minus(ID_TOKEN_CLOCK_SKEW).isAfter(now)) return refused(IdTokenRefusal.NOT_YET_VALID)

  val issuer = claims.stringOf("iss") ?: return refused(IdTokenRefusal.MALFORMED)
  val destination = claims.stringOf("dest") ?: return refused(IdTokenRefusal.MALFORMED)
  val host = httpsHostOf(destination)
  if (host == null || host != httpsHostOf(issuer)) return refused(IdTokenRefusal.WRONG_ISSUER)

  // `parse` also takes a bare handle (`acme`), which no Shopify-issued `dest` is: only a host that is already canonical.
  val shop = ShopDomain.parse(host)?.takeIf { it.normalizedShopifyHost == host }
    ?: return refused(IdTokenRefusal.NOT_A_SHOP)
  return IdTokenVerification.Verified(shop, expiresAt)
}

private fun refused(reason: IdTokenRefusal) = IdTokenVerification.Refused(reason)

private fun jsonObjectOf(encoded: String): JsonObject? = try {
  AppJson.parseToJsonElement(String(Base64.getUrlDecoder().decode(encoded), Charsets.UTF_8)) as? JsonObject
} catch (_: IllegalArgumentException) {
  null
} catch (_: SerializationException) {
  null
}

private fun JsonObject.stringOf(claim: String): String? = (get(claim) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.instantOf(claim: String): Instant? =
  (get(claim) as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.let(Instant::ofEpochSecond)

/** The lowercase host of an absolute `https` URL; null for anything else. */
private fun httpsHostOf(url: String): String? = try {
  URI(url).takeIf { it.scheme == "https" }?.host?.lowercase()
} catch (_: URISyntaxException) {
  null
}
